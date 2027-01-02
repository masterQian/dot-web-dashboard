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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.JavaScriptReplyProxy
import com.google.android.material.R as MaterialR
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var packages: PackageStore
    private lateinit var data: DataStore
    private lateinit var backups: BackupStore
    private lateinit var github: GitHubBackups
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
    private var modalAction: ((String) -> Unit)? = null
    private var modalInputAction: ((String) -> Unit)? = null
    private var modalSerial = 0
    private var modalIcon: Bitmap? = null
    private var websiteProbe: WebsiteProbe? = null
    private var exportId: String? = null
    private var transfer = LocalTransfer.PACKAGE
    private var importTarget: String? = null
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
        builtIns = BuiltInApps(this, getPreferences(MODE_PRIVATE), consoleTheme) {
            GitHubPage(this, ::configureGitHub, ::loadGitHubPage, ::browseGitHubApp).also { it.refresh() }
        }
        dialogs = ConsoleDialogs(this, consoleTheme.dark, { id -> appsById[id] }, ::respondToModal)
        packages = PackageStore(filesDir, builtIns.entries)
        data = DataStore(filesDir)
        backups = BackupStore(packages, data, cacheDir)
        github = GitHubBackups(this)
        webDownloads = WebDownloads(this, { view -> !pickerOpen && content.isShowing(view) },
            ::toast,
            state?.getBoolean("webExportPickerOpen") ?: false, packages::prepare) { preview ->
            imports.addLast(Incoming.Download(preview))
            nextImport()
        }
        exportId = state?.getString("exportId")
        importTarget = state?.getString("importTarget")
        transfer = LocalTransfer.entries.firstOrNull { it.name == state?.getString("transfer") } ?: LocalTransfer.PACKAGE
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
        state.putString("importTarget", importTarget)
        state.putString("transfer", transfer.name)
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
        if (modal != null) respondToModal(modal?.optInt("token") ?: 0, "cancel")
        else if (!showingHome) {
            val web = activeTab?.page as? WebView
            if (web?.canGoBack() == true) web.goBack() else selectTab(null)
        }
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
        val home = iconButton(R.mipmap.ic_launcher, "返回 Dot 控制台").apply {
            iconTint = null
            iconSize = dp(26)
            setOnClickListener { selectTab(null) }
        }
        tabStrip = BrowserTabs(this, ::selectById, ::closeTab, ::reorderTabs)
        bar.addView(home, LinearLayout.LayoutParams(dp(48), dp(52)))
        bar.addView(tabStrip, LinearLayout.LayoutParams(0, dp(52), 1f))
        bar.visibility = View.GONE
        content = TabContent(this, getPreferences(MODE_PRIVATE).getFloat("paneFraction", .5f), { right ->
            if (rightFocused != right) {
                rightFocused = right
                saveWorkspace()
                renderTabs()
            }
        }, { fraction ->
            getPreferences(MODE_PRIVATE).edit().putFloat("paneFraction", fraction).apply()
        }, ::collapseSplit, ::dropPlan, ::dropTab)
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        root.requestApplyInsets()
    }

    private fun initializeHome() {
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        homeView = DashboardPage(this, version, ::homeAction, ::openApp,
            { id -> if (!busy && modal == null) appsById[id]?.let(::appMenu) },
            { id -> if (!busy && modal == null) appsById[id]?.takeUnless(AppPackage::builtIn)?.let(::manageApp) },
            { id -> if (!busy && modal == null) appsById[id]?.takeUnless(AppPackage::builtIn)?.let(::confirmDelete) },
            ::reorderApps)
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
        selectTab(tab)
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

    private fun dropPlan(id: String, right: Boolean): TabContent.DropHint? {
        if (busy || modal != null) return null
        val app = appsById[id] ?: return null
        if (tabs.none { it.id == id }) return null
        if (showingHome || leftTab == null) return TabContent.DropHint(false, "打开 " + app.name, fullWidth = true)
        if (rightTab == null) {
            return if (id == leftTab?.id) null else TabContent.DropHint(true, "在右栏打开 " + app.name)
        }
        val target = if (right) rightTab else leftTab
        if (target?.id == id) return null
        val title = if (id == leftTab?.id || id == rightTab?.id) "交换左右栏"
            else (if (right) "替换右栏为 " else "替换左栏为 ") + app.name
        return TabContent.DropHint(right, title)
    }

    private fun dropTab(id: String, right: Boolean) {
        val hint = dropPlan(id, right) ?: return
        val tab = tabs.first { it.id == id }
        when {
            showingHome || leftTab == null -> {
                leftTab = tab
                rightTab = null
                showingHome = false
            }
            rightTab != null && (tab === leftTab || tab === rightTab) -> {
                val previousLeft = leftTab
                leftTab = rightTab
                rightTab = previousLeft
            }
            hint.right -> rightTab = tab
            else -> leftTab = tab
        }
        rightFocused = hint.right
        workspaceChanged()
    }

    private fun collapseSplit() {
        if (rightTab == null || busy || modal != null) return
        leftTab = activeTab
        rightTab = null
        rightFocused = false
        workspaceChanged()
    }

    private fun workspaceChanged() {
        saveWorkspace()
        renderWorkspace()
        loadNextTab()
    }

    private fun renderWorkspace() {
        bar.visibility = if (tabs.isEmpty()) View.GONE else View.VISIBLE
        if (showingHome) content.show(homeView, null, false)
        else content.show(leftTab?.page, rightTab?.page, rightTab != null)
        renderTabs()
    }

    private fun renderTabs() {
        tabStrip.render(tabs.mapNotNull { appsById[it.id] }, activeTab?.id,
            leftTab?.id?.takeIf { !showingHome && rightTab != null }, rightTab?.id?.takeUnless { showingHome })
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

    private fun chooseImport(source: ImportSource, target: String? = null, mode: LocalTransfer = LocalTransfer.PACKAGE) {
        importTarget = target
        transfer = mode
        launchPicker(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
            when (source) {
                ImportSource.LOCAL -> IMPORT_REQUEST
                ImportSource.EXTERNAL -> EXTERNAL_IMPORT_REQUEST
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
                        extra = if (pwa != null) "作为网页链接" else null, previewIcon = pwa?.icon ?: website.icon) { action ->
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

    private fun chooseExport(app: AppPackage, mode: LocalTransfer) {
        exportId = app.id
        transfer = mode
        val name = when (mode) {
            LocalTransfer.PACKAGE -> "${app.id}-v${app.version}${Formats.EXTENSION}"
            LocalTransfer.DATA -> "${app.id}-data.json"
            LocalTransfer.BOTH -> "${app.id}-v${app.version}-with-data${Formats.EXTENSION}"
        }
        launchPicker(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(if (mode == LocalTransfer.DATA) "application/json" else Formats.MIME_TYPE)
            .putExtra(Intent.EXTRA_TITLE, name), EXPORT_REQUEST)
    }

    private fun appMenu(app: AppPackage) {
        showModal(app.name, "", packageInfo = app.details())
    }

    private fun manageApp(app: AppPackage) {
        renderManagement(app, null, "正在读取云备份…")
        val loading = modalSerial
        runWork(cloudIo, {
            val repository = github.repository()
            repository to repository?.let { runCatching { github.connect().list(app.id) } }
        }, { error ->
            if (modal?.optInt("token") == loading) renderManagement(app, null, error)
        }) { (repository, result) ->
            if (modal?.optInt("token") == loading) {
                val status = when {
                    repository == null -> "请在内置「GitHub」配置私有仓库。"
                    result?.isFailure == true -> message(result.exceptionOrNull() as? Exception ?: IOException("读取失败"))
                    result?.getOrNull().isNullOrEmpty() -> "此应用还没有云备份。"
                    else -> "选择一条记录恢复用户数据。"
                }
                renderManagement(app, repository, status, result?.getOrNull().orEmpty())
            }
        }
    }

    private fun renderManagement(app: AppPackage, repository: String?, status: String, records: List<GitHubBackups.Backup> = emptyList()) {
        fun entry(label: String, action: String) = JSONObject().put("label", label).put("action", action)
        val rows = JSONArray()
        for (mode in LocalTransfer.entries) {
            rows.put(JSONObject().put("label", mode.title).put("extension", if (mode == LocalTransfer.DATA) ".json" else ".destiny")
                .put("import", "import-" + mode.name).put("export", "export-" + mode.name))
        }
        val local = JSONArray()
        if (app.canRename) local.put(entry("修改名称", "rename"))
        val cloud = JSONArray()
        if (repository != null) {
            cloud.put(entry("备份到 GitHub", "upload")).put(entry("刷新备份记录", "refresh"))
        } else {
            cloud.put(entry("打开 GitHub", "open-github"))
        }
        for (record in records) cloud.put(entry(backupDate(record), record.name))
        val sections = JSONArray()
            .put(JSONObject().put("heading", "本地").put("rows", rows).put("items", local)
                .put("status", "导入会覆盖该行所列的本机内容。请选择属于当前应用的文件。"))
            .put(JSONObject().put("heading", "最近云备份").put("status", listOfNotNull(repository, status).joinToString("\n"))
                .put("items", cloud))
        showModal("管理「" + app.name + "」", "", sections = sections) { action ->
            for (mode in LocalTransfer.entries) {
                if (action == "import-" + mode.name) {
                    chooseImport(ImportSource.LOCAL, app.id, mode)
                    return@showModal
                }
                if (action == "export-" + mode.name) {
                    chooseExport(app, mode)
                    return@showModal
                }
            }
            when (action) {
                "rename" -> if (app.canRename) renameLink(app)
                "refresh" -> manageApp(app)
                "upload" -> confirmCloudUpload(app)
                "open-github" -> openApp(GITHUB_APP_ID)
                else -> records.firstOrNull { it.name == action }?.let { confirmCloudRestore(app, it) }
            }
        }
    }

    private fun loadGitHubPage(page: GitHubPage, request: Int) {
        runWork(cloudIo, {
            val repository = github.repository()
            repository to (if (repository == null) emptyList() else github.connect().apps())
        }, { error -> page.render(request, error, emptyList()) }) { (repository, ids) ->
            val status = when {
                repository == null -> "配置私有仓库后可浏览云端应用和备份。"
                ids.isEmpty() -> "$repository · 暂无应用记录"
                else -> repository
            }
            page.render(request, status, ids)
        }
    }

    private fun refreshGitHubPage() {
        tabs.firstOrNull { it.id == GITHUB_APP_ID }?.let { (it.page as? GitHubPage)?.refresh() }
    }

    private fun browseGitHubApp(id: String) {
        if (busy || modal != null) return
        progress("正在读取云端应用…")
        runWork(cloudIo, {
            val client = github.connect()
            client.versions(id) to client.list(id)
        }, ::operationFailed) { (versions, records) ->
            busy = false
            showGitHubApp(id, versions, records)
        }
    }

    private fun showGitHubApp(id: String, versions: List<Int>, records: List<GitHubBackups.Backup>) {
        val installed = appsById[id]?.version ?: 0
        val downloadable = versions.filter { it >= installed }
        val packages = cloudSection("应用包版本", when {
            versions.isEmpty() -> "云端暂无应用包。"
            downloadable.isEmpty() -> "云端版本 " + versions.joinToString() + "，本机版本 v$installed。"
            installed > 0 -> "本机版本 v$installed"
            else -> null
        }, downloadable.map { "选择 v$it" to "version-$it" })
        val history = cloudSection("用户数据备份（最近 10 条）",
            "云端暂无用户数据。".takeIf { records.isEmpty() },
            records.map { backupDate(it) to it.name })
        showModal(id, "", sections = JSONArray().put(packages).put(history)) { action ->
            if (action.startsWith("version-")) {
                val version = action.removePrefix("version-").toIntOrNull()
                if (version != null && version in downloadable) showGitHubDownload(id, version, versions, records)
            } else records.firstOrNull { it.name == action }?.let { backup ->
                progress("正在读取用户数据…")
                runWork(cloudIo, { readCloudData(github.connect(), id, backup.name).getJSONObject(id).toString() },
                    ::operationFailed) { text ->
                    busy = false
                    showGitHubData(backup, text, 0) { showGitHubApp(id, versions, records) }
                }
            }
        }
    }

    private fun showGitHubData(backup: GitHubBackups.Backup, text: String, offset: Int, back: () -> Unit) {
        val pageSize = 8000
        val end = minOf(text.length, offset + pageSize)
        showModal(backupDate(backup), text.substring(offset, end), "下一页".takeIf { end < text.length },
            extra = "上一页".takeIf { offset > 0 }, negative = "返回备份列表", selectableDetail = true) { action ->
            when (action) {
                "accept" -> showGitHubData(backup, text, end, back)
                "extra" -> showGitHubData(backup, text, maxOf(0, offset - pageSize), back)
                else -> back()
            }
        }
    }

    private fun showGitHubDownload(id: String, version: Int, versions: List<Int>, records: List<GitHubBackups.Backup>) {
        val choices = listOf("只下载应用包" to "package") + records.map { "携带 " + backupDate(it) to it.name }
        showModal("下载 $id v$version", "选择随应用包一起导入的用户数据。", negative = "返回应用",
            sections = JSONArray().put(cloudSection("下载选项", null, choices))) { action ->
            val backup = records.firstOrNull { it.name == action }
            if (action == "package" || backup != null) downloadGitHubApp(id, version, backup)
            else showGitHubApp(id, versions, records)
        }
    }

    private fun cloudSection(heading: String, status: String?, actions: List<Pair<String, String>>): JSONObject {
        val items = JSONArray()
        for ((label, action) in actions) items.put(JSONObject().put("label", label).put("action", action))
        return JSONObject().put("heading", heading).put("status", status).put("items", items)
    }

    private fun downloadGitHubApp(id: String, version: Int, backup: GitHubBackups.Backup?) {
        progress("正在下载应用包…")
        runWork(cloudIo, {
            val client = github.connect()
            val archive = File.createTempFile("dot-github-", Formats.EXTENSION, cacheDir)
            try {
                archive.outputStream().use { client.downloadPackage(id, version, it) }
                val values = backup?.let { readCloudData(client, id, it.name) }
                val pending = packages.prepare(archive)
                if (pending.app.id != id || pending.app.version != version) {
                    pending.close()
                    throw IOException("云端文件的应用包名或版本与文件名不一致。")
                }
                if (values == null) BackupStore.Install(pending) else BackupStore.Restore(listOf(pending), values)
            } finally {
                archive.delete()
            }
        }, ::operationFailed, BackupStore.Import::close, ::presentImport)
    }

    private fun readCloudData(client: GitHubBackups.Client, id: String, name: String): JSONObject {
        val values = client.downloadData(id, name).inputStream().use(data::readBackup)
        if (values.keys().asSequence().toSet() != setOf(id)) throw IOException("此备份与应用包名不匹配")
        return values
    }

    private fun configureGitHub() {
        if (busy || modal != null) return
        progress("正在读取 GitHub 配置…")
        runWork(cloudIo, github::repository, { error ->
            busy = false
            showGitHubSettings("", true, error)
        }) { repository ->
            busy = false
            showGitHubSettings(repository.orEmpty(), repository != null)
        }
    }

    private fun showGitHubSettings(repository: String, saved: Boolean, error: String? = null) {
        showModal("GitHub 云备份设置", error ?: "浏览和下载需要 Contents 读取权限，上传备份需要读写权限。", "验证并保存",
            extra = "清除配置".takeIf { saved },
            githubConfig = JSONObject().put("repository", repository).put("saved", saved),
            submitInput = { value ->
                val form = JSONObject(value)
                val name = form.getString("repository").trim()
                val token = form.getString("token")
                progress("正在验证 GitHub 私有仓库…")
                runWork(cloudIo, { github.configure(name, token) }, { validationError ->
                    busy = false
                    showGitHubSettings(name, saved, validationError)
                }) {
                    finishOperation()
                    refreshGitHubPage()
                    toast("GitHub 私有仓库已验证并保存。")
                }
            }
        ) { action ->
            if (action == "extra") showModal("清除本机 GitHub 配置", "云端已有备份会保留。", "清除") { confirmed ->
                if (confirmed == "accept") {
                    progress("正在清除 GitHub 配置…")
                    runWork(cloudIo, github::disconnect, ::operationFailed) {
                        finishOperation()
                        refreshGitHubPage()
                    }
                }
            }
        }
    }

    private fun confirmCloudUpload(app: AppPackage) {
        showModal("备份「" + app.name + "」", "将上传用户数据。云端缺少当前版本时，也会上传应用包。", "备份") { action ->
            if (action == "accept") {
                progress("正在上传 GitHub 云备份…")
                runWork(cloudIo, { uploadCloud(app) }, ::operationFailed) {
                    finishOperation()
                    toast("已备份到 GitHub。")
                }
            }
        }
    }

    private fun uploadCloud(app: AppPackage) {
        val client = github.connect()
        val needsPackage = !client.hasPackage(app.id, app.version)
        val (file, bytes) = try {
            io.submit<Pair<File?, ByteArray>> {
                val installed = packages.get(app.id) ?: throw IOException("应用未安装")
                if (installed.version != app.version) throw IOException("应用版本已变化，请重新备份")
                val dataBytes = ByteArrayOutputStream().apply { data.export(this, installed.id, listOf(installed.id)) }.toByteArray()
                val archive = if (needsPackage) File.createTempFile("dot-cloud-", Formats.EXTENSION, cacheDir) else null
                try {
                    archive?.outputStream()?.use { packages.writeZip(installed, it) }
                    archive to dataBytes
                } catch (error: Exception) {
                    archive?.delete()
                    throw error
                }
            }.get()
        } catch (error: ExecutionException) {
            throw error.cause as? Exception ?: error
        }
        try {
            if (file != null) client.uploadPackage(app.id, app.version, file)
            client.uploadData(app.id, bytes)
        } finally {
            file?.delete()
        }
    }

    private fun confirmCloudRestore(app: AppPackage, backup: GitHubBackups.Backup) {
        showModal("恢复「" + app.name + "」", backupDate(backup) + "\n\n此记录会覆盖本机应用的用户数据。", "恢复") { action ->
            if (action == "accept") {
                progress("正在从 GitHub 恢复…")
                runWork(cloudIo, { readCloudData(github.connect(), app.id, backup.name) }, ::operationFailed) { values ->
                    reopenTabs(setOf(app.id))
                    runIo({ data.restore(values) }) {
                        finishOperation()
                        toast("已从 GitHub 恢复用户数据。")
                    }
                }
            }
        }
    }

    private fun backupDate(backup: GitHubBackups.Backup): String =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(backup.timestamp))

    private fun confirmDelete(app: AppPackage) {
        showModal("删除「" + app.name + "」", "该应用的标签页会关闭，应用文件和通过 DotStorage 保存的用户数据将被删除。", "删除", destructive = true) { confirm ->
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
        destructive: Boolean = false,
        extra: String? = null,
        negative: String? = null,
        packageInfo: JSONObject? = null,
        urlInput: String? = null,
        nameInput: String? = null,
        inputError: String? = null,
        previewIcon: Bitmap? = null,
        sections: JSONArray? = null,
        githubConfig: JSONObject? = null,
        selectableDetail: Boolean = false,
        submitInput: ((String) -> Unit)? = null,
        action: (String) -> Unit = { _ -> }
    ) {
        modal = JSONObject().put("token", ++modalSerial).put("heading", heading).put("detail", detail)
            .put("accept", accept).put("extra", extra).put("negative", negative)
            .put("destructive", destructive).put("packageInfo", packageInfo)
            .put("urlInput", urlInput).put("nameInput", nameInput).put("inputError", inputError)
            .put("sections", sections).put("githubConfig", githubConfig)
            .put("selectableDetail", selectableDetail)
        modalAction = action
        modalInputAction = submitInput
        modalIcon = previewIcon
        pushCatalog()
    }

    private fun respondToModal(token: Int, action: String, input: String = "") {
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
        else callback(action)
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
        if (requestCode !in setOf(IMPORT_REQUEST, EXPORT_REQUEST, EXTERNAL_IMPORT_REQUEST)) return
        pickerOpen = false
        busy = false
        val target = importTarget
        importTarget = null
        val uri = result?.data?.takeIf { it.scheme == "content" }
        if (resultCode != RESULT_OK || uri == null) {
            finishOperation()
            return
        }
        when (requestCode) {
            IMPORT_REQUEST -> if (target == null) enqueue(uri, ImportSource.LOCAL) else importManaged(uri, target, transfer)
            EXTERNAL_IMPORT_REQUEST -> enqueue(uri, ImportSource.EXTERNAL)
            EXPORT_REQUEST -> export(uri, transfer)
        }
    }

    private fun export(uri: Uri, mode: LocalTransfer) {
        val id = exportId ?: return operationFailed("应用未安装。")
        progress("正在导出" + mode.title + "…")
        runIo({
            if (packages.get(id)?.builtIn != false) throw IOException("应用未安装。")
            val output = contentResolver.openOutputStream(uri, "wt") ?: throw IOException("无法写入备份文件")
            output.use {
                if (mode == LocalTransfer.DATA) data.export(it, id, listOf(id))
                else backups.write(it, id, mode == LocalTransfer.BOTH)
            }
        }, ::operationFailed) {
            finishOperation()
            toast("已导出" + mode.title + "。")
        }
    }

    private fun importManaged(uri: Uri, id: String, mode: LocalTransfer) {
        progress("正在检查" + mode.title + "…")
        runIo({
            if (packages.get(id)?.builtIn != false) throw IOException("应用未安装。")
            if (mode == LocalTransfer.DATA) {
                val values = open(uri).use(data::readBackup)
                if (values.keys().asSequence().toSet() != setOf(id)) throw IOException("数据文件必须只包含当前应用的用户数据。")
                BackupStore.Restore(emptyList(), values)
            } else {
                val preview = open(uri).use { backups.inspect(it, false) }
                try {
                    preview.requireSingleApp(id)
                    if (mode == LocalTransfer.PACKAGE && preview !is BackupStore.Install) {
                        throw IOException("请选择仅包含应用包的 .destiny 文件。")
                    }
                    if (mode == LocalTransfer.BOTH && (preview !is BackupStore.Restore || !preview.values.has(id))) {
                        throw IOException("请选择包含应用包和用户数据的 .destiny 文件。")
                    }
                    preview
                } catch (error: Exception) {
                    preview.close()
                    throw error
                }
            }
        }, ::operationFailed, BackupStore.Import::close) { preview ->
            progress("正在导入" + mode.title + "…")
            reopenTabs(setOf(id), if (mode == LocalTransfer.DATA) emptySet() else setOf(id))
            runIo({
                preview.use {
                    when (it) {
                        is BackupStore.Install -> packages.install(it.pending, data)
                        is BackupStore.Restore -> packages.restore(it.apps, data, it.values)
                    }
                }
                packages.list()
            }) { apps ->
                catalog = apps
                finishOperation()
                toast("已导入" + mode.title + "。")
            }
        }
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
                runIo({
                    val preview = openIncoming(incoming).use { backups.inspect(it, false) }
                    if (preview is BackupStore.Restore) {
                        try {
                            preview.requireSingleApp(null)
                        }
                        catch (error: IOException) {
                            preview.close()
                            throw error
                        }
                    }
                    preview
                },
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
            showModal("无法更新网页应用", details + "\n\n导入版本不能低于已安装版本。") { _ ->
                discardImport(preview)
            }
            return
        }
        val action = when (current) {
            null -> "安装"
            app.version -> "覆盖"
            else -> "更新"
        }
        showModal("确认" + action + "网页应用", details, action) { choice ->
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
            showModal("无法恢复备份", detail) { _ -> discardImport(preview) }
            return
        }
        val count = preview.apps.size
        val dataCount = preview.values.length()
        val detail = "备份包含 " + count + " 个应用的文件资源和 " + dataCount + " 个应用的数据记录。同一 ID 的内容会按备份覆盖。"
        showModal("确认恢复备份", detail, "恢复") { action ->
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

    private enum class ImportSource { LOCAL, EXTERNAL }
    private enum class LocalTransfer(val title: String) {
        PACKAGE("应用包"), DATA("用户数据"), BOTH("应用包＋用户数据")
    }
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
    ) = runWork(io, task, failure, abandoned, success)

    private fun <T> runWork(
        worker: Executor,
        task: () -> T,
        failure: (String) -> Unit,
        abandoned: ((T) -> Unit)? = null,
        success: (T) -> Unit
    ) {
        worker.execute {
            try {
                val value = task()
                runOnUiThread {
                    if (!isDestroyed) success(value)
                    else if (abandoned != null) worker.execute { abandoned(value) }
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
        private val cloudIo = Executors.newSingleThreadExecutor()
        private var runningRootPrepared = false
        private const val IMPORT_REQUEST = 101
        private const val EXPORT_REQUEST = 102
        private const val EXTERNAL_IMPORT_REQUEST = 105
        private const val WEB_INPUT_REQUEST = 106
    }
}
