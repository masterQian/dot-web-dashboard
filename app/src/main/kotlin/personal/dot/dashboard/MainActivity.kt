package personal.dot.dashboard

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient.FileChooserParams
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.widget.PopupMenu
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
    private lateinit var content: TabContent
    private lateinit var bar: LinearLayout
    private lateinit var tabStrip: BrowserTabs
    private lateinit var homeView: DashboardPage
    private lateinit var runningDir: File
    private val tabs = ArrayList<Tab>()
    private var tabLoading = false
    private var libraryReady = false
    private var leftTab: Tab? = null
    private var rightTab: Tab? = null
    private var rightFocused = false
    private var showingHome = true
    private var chooseForRight = false
    private val activeTab: Tab? get() = if (showingHome) null else if (rightFocused) rightTab else leftTab
    private var catalog = emptyList<AppPackage>()
        set(value) {
            field = value
            appsById = value.associateBy(AppPackage::id)
            updateAppOrder()
        }
    private var appsById = emptyMap<String, AppPackage>()
    private var orderedApps = emptyList<AppPackage>()
    private var busy = false
    private val imports = ArrayDeque<Incoming>()
    private var pendingImport: BackupStore.Import? = null
    private var modal: JSONObject? = null
    private var modalAction: ((String, Boolean) -> Unit)? = null
    private var modalInputAction: ((String) -> Unit)? = null
    private var modalSerial = 0
    private var modalIcon: Bitmap? = null
    private var websiteProbe: WebsiteProbe? = null
    private var exportId: String? = null
    private var exportData = true
    private var pickerOpen = false
    private var webInput: WebInput? = null
    private var importLinkPending = false
    private var order = emptyList<String>()

    override fun onCreate(state: Bundle?) {
        consoleTheme = ConsoleTheme(this, getPreferences(MODE_PRIVATE))
        consoleTheme.apply()
        super.onCreate(state)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        builtIns = BuiltInApps(this, getPreferences(MODE_PRIVATE), consoleTheme)
        dialogs = ConsoleDialogs(this, consoleTheme.dark, { id -> appsById[id] }, ::respondToModal)
        packages = PackageStore(filesDir, builtIns.entries)
        data = DataStore(filesDir)
        backups = BackupStore(packages, data, cacheDir)
        webDownloads = WebDownloads(this, { view -> !pickerOpen && content.isShowing(view) },
            ::toast,
            state?.getBoolean("webExportPickerOpen") ?: false, packages::prepare) { preview ->
            imports.addLast(Incoming.Download(preview))
            nextImport()
        }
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
        nextImport()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptIncomingIntent(intent)
    }

    override fun onSaveInstanceState(state: Bundle) {
        saveWorkspace()
        if (routeSavePending) saveTabs()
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
        if (routeSavePending) saveTabs()
        pendingImport?.let { preview -> io.execute(preview::close) }
        pendingImport = null
        val downloads = imports.filterIsInstance<Incoming.Download>()
        imports.clear()
        if (downloads.isNotEmpty()) io.execute { downloads.forEach { it.preview.close() } }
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
        if (modal != null) respondToModal(modal?.optInt("token") ?: 0, "cancel", false)
        else if (!showingHome) {
            val web = activeTab?.page as? WebView
            if (web?.canGoBack() == true) web.goBack() else selectTab(null)
        }
        else if (chooseForRight) leftTab?.let(::selectTab)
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
        val split = iconButton(R.drawable.ic_split_view, "双栏选项").apply {
            setOnClickListener { showSplitMenu(it) }
        }
        bar.addView(home, LinearLayout.LayoutParams(dp(48), dp(52)))
        bar.addView(tabStrip, LinearLayout.LayoutParams(0, dp(52), 1f))
        bar.addView(split, LinearLayout.LayoutParams(dp(48), dp(52)))
        bar.visibility = View.GONE
        content = TabContent(this, getPreferences(MODE_PRIVATE).getFloat("paneFraction", .5f), { right ->
            if (rightFocused != right) {
                rightFocused = right
                saveWorkspace()
                renderTabs()
            }
        }, { fraction ->
            getPreferences(MODE_PRIVATE).edit().putFloat("paneFraction", fraction).apply()
        })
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
        content.attach(homeView)
        content.show(homeView, null, false)
        runIo({
            if (!runningRootPrepared) {
                File(filesDir, "running").deleteRecursively()
                runningRootPrepared = true
            }
            packages.recover(data)
            packages.list()
        }) { apps ->
            catalog = apps
            val removedTabs = tabs.removeAll { it.id !in appsById }
            if (leftTab?.id !in appsById) {
                leftTab = rightTab?.takeIf { it.id in appsById }
                rightTab = null
            } else if (rightTab?.id !in appsById) rightTab = null
            if (rightTab == null) rightFocused = false
            if (leftTab == null) showingHome = true
            libraryReady = true
            if (removedTabs) {
                saveTabs()
                saveWorkspace()
            }
            renderWorkspace()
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
        val preferences = getPreferences(MODE_PRIVATE)
        leftTab = tabs.firstOrNull { it.id == preferences.getString("leftTab", null) }
        rightTab = tabs.firstOrNull { it !== leftTab && it.id == preferences.getString("rightTab", null) }
        showingHome = preferences.getBoolean("showingHome", true)
        rightFocused = rightTab != null && preferences.getBoolean("rightFocused", false)
    }

    private fun saveTabs() {
        content.removeCallbacks(saveRoutes)
        routeSavePending = false
        val entries = JSONArray()
        for (tab in tabs) entries.put(JSONObject().put("id", tab.id).put("url", tab.route))
        getPreferences(MODE_PRIVATE).edit().putString("openTabs", entries.toString()).apply()
    }

    private var routeSavePending = false
    private val saveRoutes = Runnable { saveTabs() }

    private fun scheduleTabSave() {
        if (routeSavePending) return
        routeSavePending = true
        content.postDelayed(saveRoutes, 350)
    }

    private fun saveWorkspace() {
        getPreferences(MODE_PRIVATE).edit().putString("leftTab", leftTab?.id).putString("rightTab", rightTab?.id)
            .putBoolean("showingHome", showingHome).putBoolean("rightFocused", rightFocused).apply()
    }

    private fun openApp(id: String) {
        if (busy || modal != null || id !in appsById) return
        val tab = tabs.firstOrNull { it.id == id } ?: Tab(id).also {
            tabs.add(it)
            saveTabs()
        }
        if (chooseForRight && tab !== leftTab) showOnRight(tab) else selectTab(tab)
    }

    private fun loadNextTab() {
        if (!libraryReady || tabLoading || busy || showingHome || isDestroyed) return
        val tab = sequenceOf(activeTab, leftTab, rightTab).filterNotNull().firstOrNull { it.page == null } ?: return
        val app = appsById[tab.id] ?: return
        if (app.builtIn && app.link == null) {
            showTabPage(tab, builtIns.createPage(app.id))
            loadNextTab()
            return
        }
        if (app.link != null) {
            showWebTab(tab, app)
            content.postOnAnimation { loadNextTab() }
            return
        }
        tabLoading = true
        runIo({
            packages.copyForTab(app, File(runningDir, UUID.randomUUID().toString()))
        }, { error ->
            tabLoading = false
            if (!tab.closed) {
                closeTab(tab.id)
                operationFailed("无法打开应用。 " + error)
            }
            loadNextTab()
        }, { snapshot -> snapshot.root?.deleteRecursively() }) { snapshot ->
            tabLoading = false
            if (tab.closed) {
                snapshot.root?.let { root -> io.execute { root.deleteRecursively() } }
            } else {
                tab.snapshot = snapshot.root
                showWebTab(tab, snapshot)
            }
            content.postOnAnimation { loadNextTab() }
        }
    }

    private fun showWebTab(tab: Tab, app: AppPackage) {
        val web = OfflineWeb(this, app, { text, reply -> storageMessage(tab, text, reply) }, {
            if (!tab.closed) {
                closeTab(tab.id)
                operationFailed("「" + app.name + "」的网页渲染进程已退出。")
            }
        }, { url ->
            if (!tab.closed && tab.route != url) {
                tab.route = url
                scheduleTabSave()
            }
        }, webDownloads, { toast("当前页面的下载未能由控制台接管。") }, ::chooseWebFile)
        showTabPage(tab, web.view)
        web.start(tab.route)
    }

    private fun showTabPage(tab: Tab, view: View) {
        tab.page = view
        content.attach(view)
        renderWorkspace()
        pushCatalog()
    }

    private fun selectById(id: String) {
        if (!busy && modal == null) tabs.firstOrNull { it.id == id }?.let(::selectTab)
    }

    private fun selectTab(tab: Tab?) {
        chooseForRight = false
        showingHome = tab == null
        when {
            tab == null -> homeView.resetSearchFocus()
            tab === leftTab -> rightFocused = false
            tab === rightTab -> rightFocused = true
            rightFocused -> rightTab = tab
            else -> leftTab = tab
        }
        workspaceChanged()
    }

    private fun showSplitMenu(anchor: View) {
        if (busy || modal != null) return
        val menu = PopupMenu(this, anchor)
        val choices = tabs.filter { it !== leftTab && it !== rightTab }
        for (tab in choices) {
            val app = appsById[tab.id] ?: continue
            menu.menu.add("右栏打开 " + app.name).setOnMenuItemClickListener {
                showOnRight(tab)
                true
            }
        }
        menu.menu.add("从控制台选择右栏应用").setOnMenuItemClickListener {
            selectTab(null)
            chooseForRight = true
            true
        }
        if (rightTab != null) {
            menu.menu.add("交换左右栏").setOnMenuItemClickListener {
                val left = leftTab
                leftTab = rightTab
                rightTab = left
                rightFocused = !rightFocused
                workspaceChanged()
                true
            }
            menu.menu.add("退出双栏").setOnMenuItemClickListener {
                leftTab = activeTab
                rightTab = null
                rightFocused = false
                workspaceChanged()
                true
            }
        }
        menu.show()
    }

    private fun showOnRight(tab: Tab) {
        chooseForRight = false
        showingHome = false
        rightTab = tab
        rightFocused = true
        workspaceChanged()
    }

    private fun workspaceChanged() {
        saveWorkspace()
        renderWorkspace()
        loadNextTab()
    }

    private fun renderWorkspace() {
        bar.visibility = if (showingHome) View.GONE else View.VISIBLE
        if (showingHome) content.show(homeView, null, false)
        else content.show(leftTab?.page, rightTab?.page, rightTab != null)
        renderTabs()
    }

    private fun renderTabs() {
        if (!showingHome) tabStrip.render(tabs.mapNotNull { appsById[it.id] }, activeTab?.id,
            leftTab?.id?.takeIf { rightTab != null }, rightTab?.id)
    }

    private fun reorderTabs(ids: List<String>) {
        val visible = tabs.filter { it.id in appsById }.associateBy(Tab::id)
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
        if (leftTab === tab) {
            leftTab = rightTab ?: tabs.getOrNull(index) ?: tabs.lastOrNull()
            rightTab = null
            if (leftTab == null) showingHome = true
        } else if (rightTab === tab) {
            rightTab = null
        }
        if (rightTab == null) rightFocused = false
        stopTab(tab)
        saveTabs()
        workspaceChanged()
        pushCatalog()
    }

    private fun reopenTabs(ids: Set<String>, resetRoutes: Set<String> = ids) {
        var changed = false
        for (index in tabs.indices) {
            val previous = tabs[index]
            if (previous.id !in ids) continue
            val replacement = Tab(previous.id, previous.route.takeUnless { previous.id in resetRoutes })
            tabs[index] = replacement
            if (leftTab === previous) leftTab = replacement
            if (rightTab === previous) rightTab = replacement
            stopTab(previous)
            changed = true
        }
        if (changed) saveTabs()
        renderWorkspace()
    }

    private fun stopTab(tab: Tab) {
        tab.closed = true
        tab.page?.let(::disposeView)
        tab.snapshot?.let { root -> io.execute { root.deleteRecursively() } }
    }

    private fun disposeView(view: View) {
        webInput?.takeIf { it.view === view }?.let {
            webInput = null
            it.callback.onReceiveValue(null)
        }
        if (view is WebView) webDownloads.detach(view)
        content.removeView(view)
        if (view is WebView) view.destroy()
    }

    private class Tab(val id: String, var route: String? = null) {
        var snapshot: File? = null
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
        updateAppOrder()
        getPreferences(MODE_PRIVATE).edit().putString("appOrder", JSONArray(order).toString()).apply()
        pushCatalog()
    }

    private fun updateAppOrder() {
        val positions = order.withIndex().associate { it.value to it.index }
        orderedApps = catalog.sortedBy { positions[it.id] ?: Int.MAX_VALUE }
    }

    private fun pushCatalog() {
        homeView.render(orderedApps,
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
            catalog = apps
            reopenTabs(setOf(id))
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
        showModal(app.name, "", "导出", extra = if (app.canRename) "改名" else "删除",
            negative = "删除".takeIf { app.canRename }, packageInfo = app.details()) { action, _ ->
            when (action) {
                "accept" -> chooseExport(app)
                "extra" -> if (app.canRename) renameLink(app) else confirmDelete(app)
                "negative" -> confirmDelete(app)
            }
        }
    }

    private fun confirmDelete(app: AppPackage) {
        showModal("删除「" + app.name + "」", "该应用的标签页会关闭，应用文件和通过 DotStorage 保存的用户数据将被删除。", "删除", destructive = true) { confirm, _ ->
            if (confirm == "accept") {
                progress("正在删除应用…")
                runIo({ packages.delete(app.id, data) }, ::operationFailed) {
                    order = order.filter { it != app.id }
                    getPreferences(MODE_PRIVATE).edit().putString("appOrder", JSONArray(order).toString()).apply()
                    catalog = catalog.filterNot { it.id == app.id }
                    closeTab(app.id)
                    finishOperation()
                }
            }
        }
    }

    private fun renameLink(app: AppPackage, input: String = app.name, error: String? = null) {
        showModal("修改网页链接名称", "", "保存", nameInput = input, inputError = error, submitInput = { value ->
            val title = try {
                AppPackage.displayName(value)
            } catch (invalid: IOException) {
                renameLink(app, value, invalid.message)
                null
            }
            if (title != null && title != app.name) {
                progress("正在保存名称…")
                runIo({ packages.renameLink(app.id, title) }, ::operationFailed) { renamed ->
                    updateCatalog(renamed)
                    renderTabs()
                    finishOperation()
                }
            }
        })
    }

    private fun updateCatalog(vararg changed: AppPackage) {
        val byId = catalog.associateBy(AppPackage::id).toMutableMap()
        changed.forEach { byId[it.id] = it }
        catalog = byId.values.sortedWith(compareBy(AppPackage::name, AppPackage::id))
    }

    private fun showModal(
        heading: String,
        detail: String,
        accept: String? = null,
        checkbox: Boolean = false,
        destructive: Boolean = false,
        extra: String? = null,
        negative: String? = null,
        packageInfo: JSONObject? = null,
        urlInput: String? = null,
        nameInput: String? = null,
        inputError: String? = null,
        previewIcon: Bitmap? = null,
        submitInput: ((String) -> Unit)? = null,
        action: (String, Boolean) -> Unit = { _, _ -> }
    ) {
        modal = JSONObject().put("token", ++modalSerial).put("heading", heading).put("detail", detail)
            .put("accept", accept).put("extra", extra).put("negative", negative).put("checkbox", checkbox)
            .put("destructive", destructive).put("packageInfo", packageInfo)
            .put("urlInput", urlInput).put("nameInput", nameInput).put("inputError", inputError)
        modalAction = action
        modalInputAction = submitInput
        modalIcon = previewIcon
        pushCatalog()
    }

    private fun respondToModal(token: Int, action: String, checked: Boolean, input: String = "") {
        val selected = modal ?: return
        if (selected.optInt("token") != token) return
        val callback = modalAction ?: return
        val inputAction = modalInputAction
        modal = null
        modalAction = null
        modalInputAction = null
        modalIcon = null
        if (action == "accept" && selected.has("urlInput")) probeWebsite(input)
        else if (action == "accept" && inputAction != null) inputAction(input)
        else callback(action, checked)
        pushCatalog()
        nextImport()
        loadNextTab()
    }

    private fun progress(heading: String) {
        busy = true
        modal = JSONObject().put("token", ++modalSerial).put("heading", heading).put("progress", true)
        modalAction = null
        modalInputAction = null
        modalIcon = null
        pushCatalog()
    }

    private fun launchPicker(intent: Intent, code: Int) {
        try {
            if (showingHome) homeView.resetSearchFocus()
            pickerOpen = true
            busy = true
            @Suppress("DEPRECATION")
            startActivityForResult(intent, code)
        }
        catch (_: android.content.ActivityNotFoundException) {
            pickerOpen = false
            if (code == WEB_INPUT_REQUEST) {
                val pending = webInput
                webInput = null
                pending?.callback?.onReceiveValue(null)
            }
            operationFailed("设备上没有可用的系统文件选择器。")
        }
    }

    private fun chooseWebFile(view: WebView, params: FileChooserParams, callback: ValueCallback<Array<Uri>>): Boolean {
        if (busy || modal != null || pickerOpen || webDownloads.pickerOpen || !content.isShowing(view) ||
            params.mode !in setOf(FileChooserParams.MODE_OPEN, FileChooserParams.MODE_OPEN_MULTIPLE)) return false
        val mimeTypes = params.acceptTypes.flatMap { it.split(',') }.mapNotNull { value ->
            val type = value.trim().lowercase(java.util.Locale.ROOT)
            when {
                type.startsWith('.') -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(type.drop(1))
                '/' in type -> type
                else -> null
            }
        }.distinct()
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mimeTypes.singleOrNull() ?: "*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
        if (mimeTypes.size > 1 && "*/*" !in mimeTypes) {
            intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
        }
        webInput = WebInput(view, callback)
        launchPicker(intent, WEB_INPUT_REQUEST)
        return true
    }

    @Deprecated("Uses the framework document picker without additional dependencies.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, result: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, result)
        if (requestCode == WebDownloads.PICKER_REQUEST) {
            webDownloads.pickerResult(resultCode, result)
            return
        }
        if (requestCode == WEB_INPUT_REQUEST) {
            val pending = webInput
            webInput = null
            pickerOpen = false
            if (pending != null) {
                val files = FileChooserParams.parseResult(resultCode, result)?.filter {
                    it.scheme == "content" && DocumentsContract.isDocumentUri(this, it)
                }?.distinct()?.toTypedArray()
                pending.callback.onReceiveValue(files?.takeIf { it.isNotEmpty() })
            }
            finishOperation()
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
        imports.addLast(Incoming.Document(uri, source))
        nextImport()
    }

    private fun nextImport() {
        if (busy || modal != null) return
        if (imports.isEmpty()) {
            if (importLinkPending) {
                importLinkPending = false
                chooseImport(ImportSource.EXTERNAL)
            }
            return
        }
        when (val incoming = imports.removeFirst()) {
            is Incoming.Download -> presentImport(incoming.preview)
            is Incoming.Document -> {
                progress("正在检查导入文件…")
                runIo({ openIncoming(incoming).use { backups.inspect(it, incoming.source == ImportSource.RESTORE) } },
                    ::operationFailed, BackupStore.Import::close, ::presentImport)
            }
        }
    }

    private fun presentImport(preview: BackupStore.Import) {
        pendingImport = preview
        when (preview) {
            is BackupStore.Install -> confirmInstall(preview)
            is BackupStore.Restore -> confirmRestore(preview)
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
                runIo({ preview.use { packages.install(it.pending, data) } }, ::operationFailed) { installed ->
                    updateCatalog(installed)
                    reopenTabs(setOf(installed.id))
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
                val restart = restoredIds + preview.values.keys().asSequence().toSet()
                runIo({
                    preview.use { packages.restore(it.apps, data, it.values) }
                    packages.list()
                }, ::operationFailed) { apps ->
                    catalog = apps
                    reopenTabs(restart, restoredIds)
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
        modalInputAction = null
        modalIcon = null
        pushCatalog()
        loadNextTab()
        nextImport()
    }

    private enum class ImportSource { LOCAL, EXTERNAL, RESTORE }
    private class WebInput(val view: WebView, val callback: ValueCallback<Array<Uri>>)

    private sealed interface Incoming {
        data class Document(val uri: Uri, val source: ImportSource) : Incoming
        data class Download(val preview: BackupStore.Install) : Incoming
    }

    private fun openIncoming(incoming: Incoming.Document): InputStream {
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
        private const val WEB_INPUT_REQUEST = 106
    }
}
