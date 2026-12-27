package com.unixshells.devbrowser

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Process
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.*
import androidx.documentfile.provider.DocumentFile
import android.provider.DocumentsContract
import android.util.Base64
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.PopupMenu
import android.util.Log
import java.net.URLEncoder

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "DevBrowser"
        private const val CDP_HTTP_PORT = 9222
        private const val CDP_WS_PORT = 9223
        private const val DEVTOOLS_PORT = 9224
        private const val PREF_OVERRIDES_TREE_URI = "overrides_tree_uri"
    }

    // Views
    private lateinit var browserContainer: FrameLayout
    private lateinit var devtoolsWebView: WebView
    private lateinit var urlBar: EditText
    private lateinit var contentLayout: LinearLayout
    private lateinit var divider: View
    private lateinit var btnDevTools: ImageButton
    private lateinit var btnDesktopToggle: ImageButton
    private lateinit var btnTabs: ImageButton
    private lateinit var tabStrip: HorizontalScrollView
    private lateinit var tabContainer: LinearLayout
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var findCount: TextView

    // State
    private lateinit var tabManager: TabManager
    private var cdpBridge: CDPBridge? = null
    private var devToolsServer: DevToolsServer? = null
    private var isDevToolsVisible = false
    private var isTabStripVisible = false
    private var dockMode = DockMode.BOTTOM
    private lateinit var prefs: SharedPreferences

    // WebView file chooser: only one Android picker can be active at a time.
    private var pendingFilePathCallback: ValueCallback<Array<Uri>>? = null
    @Volatile private var overridesRoot: DocumentFile? = null
    @Volatile private var overridesEnabled: Boolean = false
    private val overridesFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) {
            Log.i(TAG, "Overrides folder selection cancelled")
            Toast.makeText(this, "Folder access was not granted", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }

        try {
            val permissionFlags =
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            contentResolver.takePersistableUriPermission(uri, permissionFlags)

            val selectedRoot = DocumentFile.fromTreeUri(this, uri)
            if (selectedRoot == null || !selectedRoot.exists() || !selectedRoot.isDirectory) {
                throw IllegalStateException("The selected location is not an accessible folder")
            }

            overridesRoot = selectedRoot
            prefs.edit().putString(PREF_OVERRIDES_TREE_URI, uri.toString()).apply()
            Log.i(TAG, "Overrides folder permission granted and saved: $uri")
            Toast.makeText(
                this,
                "Folder access granted: ${selectedRoot.name ?: "Selected folder"}",
                Toast.LENGTH_LONG
            ).show()
            notifyDevToolsOverridesReady()
        } catch (e: Exception) {
            Log.e(TAG, "Overrides folder permission failed", e)
            Toast.makeText(this, "Folder permission failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingFilePathCallback
        pendingFilePathCallback = null
        callback?.onReceiveValue(
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        )
    }

    enum class DockMode { BOTTOM, RIGHT }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("devbrowser_settings", Context.MODE_PRIVATE)
        restoreOverridesRoot()

        findViews()
        setupWindowInsets()
        setupTabManager()
        setupDevToolsWebView()
        setupToolbar()
        setupFindInPage()
        setupDividerDrag()

        // Enable WebView debugging for CDP
        WebView.setWebContentsDebuggingEnabled(true)

        startServers()

        // Create first tab
        val intentUrl = intent?.dataString
        tabManager.createTab(intentUrl ?: "https://www.google.com")
    }

    private fun restoreOverridesRoot() {
        val savedUriString = prefs.getString(PREF_OVERRIDES_TREE_URI, null) ?: return
        try {
            val savedUri = Uri.parse(savedUriString)
            val hasPermission = contentResolver.persistedUriPermissions.any {
                it.uri == savedUri && (it.isReadPermission || it.isWritePermission)
            }
            if (hasPermission) {
                val root = DocumentFile.fromTreeUri(this, savedUri)
                if (root != null && root.exists() && root.isDirectory) {
                    overridesRoot = root
                    Log.i(TAG, "Restored Overrides folder: ${root.name} ($savedUri)")
                    return
                }
            }
            Log.w(TAG, "Saved Overrides folder permission is no longer valid, clearing preference")
            prefs.edit().remove(PREF_OVERRIDES_TREE_URI).apply()
            overridesRoot = null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restore Overrides folder", e)
            prefs.edit().remove(PREF_OVERRIDES_TREE_URI).apply()
            overridesRoot = null
        }
    }

    private fun notifyDevToolsOverridesReady() {
        val folderNameJson = org.json.JSONObject.quote(overridesRoot?.name ?: "")
        val hasFolder = overridesRoot != null
        val js = """
            (function() {
                window.__androidOverridesHasFolder = $hasFolder;
                window.__androidOverridesFolderName = $folderNameJson;
                if (typeof window.__androidOverridesFolderReady === 'function') {
                    window.__androidOverridesFolderReady($folderNameJson);
                }
            })();
        """.trimIndent()
        devtoolsWebView.post {
            devtoolsWebView.evaluateJavascript(js, null)
        }
    }

    private fun setupWindowInsets() {
        val rootLayout = findViewById<LinearLayout>(R.id.rootLayout)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            val systemBars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }
    }

    private fun findViews() {
        browserContainer = findViewById(R.id.browserContainer)
        devtoolsWebView = findViewById(R.id.devtoolsWebView)
        urlBar = findViewById(R.id.urlBar)
        contentLayout = findViewById(R.id.contentLayout)
        divider = findViewById(R.id.divider)
        btnDevTools = findViewById(R.id.btnDevTools)
        btnDesktopToggle = findViewById(R.id.btnDesktopToggle)
        btnTabs = findViewById(R.id.btnTabs)
        tabStrip = findViewById(R.id.tabStrip)
        tabContainer = findViewById(R.id.tabContainer)
        findBar = findViewById(R.id.findBar)
        findInput = findViewById(R.id.findInput)
        findCount = findViewById(R.id.findCount)
    }

    private fun setupTabManager() {
        tabManager = TabManager(
            context = this,
            onTabChanged = { tab ->
                browserContainer.removeAllViews()
                (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
                browserContainer.addView(
                    tab.webView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                urlBar.setText(tab.url)
                setupDownloadListener(tab.webView)
                updateTabStrip()
            },
            onTabListChanged = { updateTabStrip() },
            onPageStarted = { url -> urlBar.setText(url) },
            onPageFinished = { url -> urlBar.setText(url) },
            onTitleChanged = { _ -> updateTabStrip() },
            onShowFileChooser = { callback, params -> showWebFileChooser(callback, params) },
            getOverrideResponse = { url -> overrideResponseForUrl(url) }
        )

        tabManager.updateDesktopMode(prefs.getBoolean("desktop_mode_default", true))
    }

    private fun showWebFileChooser(
        callback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams
    ): Boolean {
        pendingFilePathCallback?.onReceiveValue(null)
        pendingFilePathCallback = callback
        return try {
            fileChooserLauncher.launch(params.createIntent())
            true
        } catch (error: Exception) {
            pendingFilePathCallback = null
            callback.onReceiveValue(null)
            Log.e(TAG, "Unable to open file picker", error)
            false
        }
    }

    private fun setupDownloadListener(webView: WebView) {
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val request = DownloadManager.Request(Uri.parse(url))
                request.setMimeType(mimeType)
                request.addRequestHeader("User-Agent", userAgent)

                val filename = URLUtil.guessFileName(url, contentDisposition, mimeType)
                request.setTitle(filename)
                request.setDescription("Downloading $filename")
                request.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                request.setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, filename
                )

                val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                dm.enqueue(request)
                Toast.makeText(this, "Downloading: $filename", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Log.e(TAG, "Download failed: ${e.message}")
                Toast.makeText(this, "Download failed", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupDevToolsWebView() {
        devtoolsWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }

        devtoolsWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView, request: WebResourceRequest
            ): Boolean = false

            override fun onPageFinished(view: WebView, url: String) {
                if (overridesRoot != null) {
                    notifyDevToolsOverridesReady()
                }
            }
        }

        devtoolsWebView.addJavascriptInterface(OverridesBridge(), "AndroidOverrides")
        devtoolsWebView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                Log.d(TAG, "DevTools: ${consoleMessage.message()}")
                return true
            }
        }
    }

    private fun setupToolbar() {
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener {
            tabManager.activeTab?.webView?.let { wv ->
                if (wv.canGoBack()) wv.goBack()
            }
        }

        findViewById<ImageButton>(R.id.btnForward).setOnClickListener {
            tabManager.activeTab?.webView?.let { wv ->
                if (wv.canGoForward()) wv.goForward()
            }
        }

        findViewById<ImageButton>(R.id.btnRefresh).setOnClickListener {
            tabManager.activeTab?.webView?.reload()
        }

        btnDesktopToggle.setOnClickListener { toggleDesktopMode() }
        btnDevTools.setOnClickListener { toggleDevTools() }
        btnTabs.setOnClickListener { toggleTabStrip() }
        findViewById<ImageButton>(R.id.btnMenu).setOnClickListener { showMenu(it) }

        urlBar.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER &&
                 event.action == KeyEvent.ACTION_DOWN)
            ) {
                navigateToUrl(urlBar.text.toString())
                urlBar.clearFocus()
                true
            } else false
        }

        updateDesktopToggleIcon()
    }

    private fun setupFindInPage() {
        findInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString() ?: ""
                if (query.isNotEmpty()) {
                    tabManager.activeTab?.webView?.findAllAsync(query)
                } else {
                    tabManager.activeTab?.webView?.clearMatches()
                    findCount.text = ""
                }
            }
        })

        tabManager.activeTab?.webView?.setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
            findCount.text = if (numberOfMatches > 0) {
                "${activeMatchOrdinal + 1}/$numberOfMatches"
            } else {
                "0/0"
            }
        }

        findViewById<ImageButton>(R.id.findNext).setOnClickListener {
            tabManager.activeTab?.webView?.findNext(true)
        }

        findViewById<ImageButton>(R.id.findPrev).setOnClickListener {
            tabManager.activeTab?.webView?.findNext(false)
        }

        findViewById<ImageButton>(R.id.findClose).setOnClickListener {
            hideFindBar()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDividerDrag() {
        divider.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_MOVE) {
                val containerParams = browserContainer.layoutParams as LinearLayout.LayoutParams
                val devParams = devtoolsWebView.layoutParams as LinearLayout.LayoutParams

                if (dockMode == DockMode.BOTTOM) {
                    val totalHeight = contentLayout.height - divider.height
                    val browserHeight = (event.rawY - contentLayout.top).toInt()
                        .coerceIn(totalHeight / 5, totalHeight * 4 / 5)
                    containerParams.weight = 0f
                    containerParams.height = browserHeight
                    devParams.weight = 0f
                    devParams.height = totalHeight - browserHeight
                } else {
                    val totalWidth = contentLayout.width - divider.width
                    val browserWidth = (event.rawX - contentLayout.left).toInt()
                        .coerceIn(totalWidth / 5, totalWidth * 4 / 5)
                    containerParams.weight = 0f
                    containerParams.width = browserWidth
                    devParams.weight = 0f
                    devParams.width = totalWidth - browserWidth
                }

                browserContainer.layoutParams = containerParams
                devtoolsWebView.layoutParams = devParams
                contentLayout.requestLayout()
            }
            true
        }
    }

    private fun startServers() {
        val pid = Process.myPid()
        Log.d(TAG, "PID: $pid")

        val httpPort = prefs.getInt("cdp_http_port", CDP_HTTP_PORT)
        val wsPort = prefs.getInt("cdp_ws_port", CDP_WS_PORT)

        cdpBridge = CDPBridge(httpPort, wsPort).apply { start(pid) }
        devToolsServer = DevToolsServer(this@MainActivity, DEVTOOLS_PORT).apply { start() }

        Log.d(TAG, "Servers started - HTTP:$httpPort WS:$wsPort DevTools:$DEVTOOLS_PORT")
    }

    // ─── DevTools ────────────────────────────────────────

    private fun toggleDevTools() {
        if (isDevToolsVisible) hideDevTools() else showDevTools()
    }

    private fun showDevTools() {
        val containerParams = browserContainer.layoutParams as LinearLayout.LayoutParams
        val devtoolsParams = devtoolsWebView.layoutParams as LinearLayout.LayoutParams

        if (dockMode == DockMode.BOTTOM) {
            contentLayout.orientation = LinearLayout.VERTICAL
            containerParams.apply { weight = 1f; height = 0; width = ViewGroup.LayoutParams.MATCH_PARENT }
            devtoolsParams.apply { weight = 1f; height = 0; width = ViewGroup.LayoutParams.MATCH_PARENT }
            divider.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (6 * resources.displayMetrics.density).toInt()
            )
        } else {
            contentLayout.orientation = LinearLayout.HORIZONTAL
            containerParams.apply { weight = 1f; width = 0; height = ViewGroup.LayoutParams.MATCH_PARENT }
            devtoolsParams.apply { weight = 1f; width = 0; height = ViewGroup.LayoutParams.MATCH_PARENT }
            divider.layoutParams = LinearLayout.LayoutParams(
                (6 * resources.displayMetrics.density).toInt(), ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        browserContainer.layoutParams = containerParams
        devtoolsWebView.layoutParams = devtoolsParams
        divider.visibility = View.VISIBLE
        devtoolsWebView.visibility = View.VISIBLE

        val cdpPort = prefs.getInt("cdp_http_port", CDP_HTTP_PORT)

        Thread {
            try {
                Thread.sleep(500)

                val conn = java.net.URL("http://127.0.0.1:$cdpPort/json").openConnection()
                    as java.net.HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                val json = conn.inputStream.bufferedReader().readText()
                conn.disconnect()

                Log.d(TAG, "CDP /json response: $json")

                val idMatch = Regex(""""id"\s*:\s*"([^"]+)"""").findAll(json)
                val urlMatch = Regex(""""url"\s*:\s*"([^"]+)"""").findAll(json)

                val ids = idMatch.map { it.groupValues[1] }.toList()
                val urls = urlMatch.map { it.groupValues[1] }.toList()

                var pageId = ids.firstOrNull() ?: ""
                for (i in ids.indices) {
                    if (i < urls.size && !urls[i].contains("devtools_app") && !urls[i].contains("9224")) {
                        pageId = ids[i]
                        break
                    }
                }

                Log.d(TAG, "Discovered page ID: $pageId")

                val devtoolsUrl = "http://localhost:$DEVTOOLS_PORT/devtools_app.html" +
                    "?ws=127.0.0.1:$cdpPort/devtools/page/$pageId"

                runOnUiThread {
                    Log.d(TAG, "Loading DevTools: $devtoolsUrl")
                    devtoolsWebView.loadUrl(devtoolsUrl)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to discover page ID: ${e.message}", e)
                runOnUiThread {
                    val devtoolsUrl = "http://localhost:$DEVTOOLS_PORT/devtools_app.html" +
                        "?ws=127.0.0.1:$cdpPort"
                    Log.d(TAG, "Loading DevTools (fallback): $devtoolsUrl")
                    devtoolsWebView.loadUrl(devtoolsUrl)
                }
            }
        }.start()

        btnDevTools.setColorFilter(Color.parseColor("#4fc3f7"))
        isDevToolsVisible = true
    }

    private fun hideDevTools() {
        val containerParams = browserContainer.layoutParams as LinearLayout.LayoutParams
        containerParams.apply { weight = 1f; height = 0; width = ViewGroup.LayoutParams.MATCH_PARENT }
        browserContainer.layoutParams = containerParams

        contentLayout.orientation = LinearLayout.VERTICAL
        divider.visibility = View.GONE
        devtoolsWebView.visibility = View.GONE
        devtoolsWebView.loadUrl("about:blank")

        btnDevTools.setColorFilter(Color.parseColor("#aaaaaa"))
        isDevToolsVisible = false
    }

    private fun sendInspectCommand() {
        if (!isDevToolsVisible) showDevTools()
        devtoolsWebView.evaluateJavascript("""
            (function() {
                if (window.InspectorFrontendHost) {
                    window.InspectorFrontendHost.enterInspectElementMode();
                }
            })();
        """.trimIndent(), null)
    }

    // ─── Desktop Mode ────────────────────────────────────

    private fun toggleDesktopMode() {
        tabManager.updateDesktopMode(!tabManager.isDesktopMode)
        updateDesktopToggleIcon()
    }

    private fun updateDesktopToggleIcon() {
        if (tabManager.isDesktopMode) {
            btnDesktopToggle.setImageResource(R.drawable.ic_desktop)
            btnDesktopToggle.setColorFilter(Color.parseColor("#4fc3f7"))
        } else {
            btnDesktopToggle.setImageResource(R.drawable.ic_phone)
            btnDesktopToggle.setColorFilter(Color.parseColor("#aaaaaa"))
        }
    }

    // ─── Tabs ────────────────────────────────────────────

    private fun toggleTabStrip() {
        isTabStripVisible = !isTabStripVisible
        tabStrip.visibility = if (isTabStripVisible) View.VISIBLE else View.GONE
        btnTabs.setColorFilter(
            Color.parseColor(if (isTabStripVisible) "#4fc3f7" else "#aaaaaa")
        )
        if (isTabStripVisible) updateTabStrip()
    }

    private fun updateTabStrip() {
        tabContainer.removeAllViews()
        val tabs = tabManager.allTabs
        val activeTab = tabManager.activeTab

        for ((index, tab) in tabs.withIndex()) {
            val tabView = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(12, 4, 4, 4)
                val isActive = tab == activeTab
                setBackgroundColor(
                    if (isActive) Color.parseColor("#252545") else Color.TRANSPARENT
                )

                setOnClickListener { tabManager.switchToTab(index) }
            }

            val titleView = TextView(this).apply {
                text = if (tab.title.length > 20) tab.title.take(20) + "..." else tab.title
                textSize = 12f
                setTextColor(Color.parseColor("#cccccc"))
                maxLines = 1
                typeface = Typeface.DEFAULT
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val closeBtn = ImageButton(this).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(Color.parseColor("#cccccc"))
                setBackgroundColor(Color.TRANSPARENT)
                layoutParams = LinearLayout.LayoutParams(
                    (28 * resources.displayMetrics.density).toInt(),
                    (28 * resources.displayMetrics.density).toInt()
                )
                setPadding(
                    (4 * resources.displayMetrics.density).toInt(),
                    (4 * resources.displayMetrics.density).toInt(),
                    (4 * resources.displayMetrics.density).toInt(),
                    (4 * resources.displayMetrics.density).toInt()
                )
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setOnClickListener { tabManager.closeTab(index) }
            }

            tabView.addView(titleView)
            tabView.addView(closeBtn)

            val params = LinearLayout.LayoutParams(
                (160 * resources.displayMetrics.density).toInt(),
                LinearLayout.LayoutParams.MATCH_PARENT
            ).apply { marginEnd = (2 * resources.displayMetrics.density).toInt() }

            tabContainer.addView(tabView, params)
        }

        val addBtn = TextView(this).apply {
            text = "+"
            textSize = 18f
            setTextColor(Color.parseColor("#4fc3f7"))
            gravity = Gravity.CENTER
            setPadding(16, 0, 16, 0)
            setOnClickListener {
                tabManager.createTab("about:blank")
            }
        }
        tabContainer.addView(
            addBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        )
    }

    // ─── Find in Page ────────────────────────────────────

    private fun showFindBar() {
        findBar.visibility = View.VISIBLE
        findInput.requestFocus()
        findInput.text.clear()
    }

    private fun hideFindBar() {
        findBar.visibility = View.GONE
        tabManager.activeTab?.webView?.clearMatches()
        findInput.text.clear()
        findCount.text = ""
    }

    // ─── Navigation ──────────────────────────────────────

    private fun navigateToUrl(input: String) {
        val url = when {
            input.startsWith("http://") || input.startsWith("https://") -> input
            input.startsWith("localhost") || input.startsWith("127.0.0.1") ||
                input.startsWith("10.0.2.2") -> "http://$input"
            input.contains(".") && !input.contains(" ") -> "https://$input"
            else -> "https://www.google.com/search?q=${URLEncoder.encode(input, "UTF-8")}"
        }
        tabManager.activeTab?.webView?.loadUrl(url)
    }

    private fun viewPageSource() {
        val webView = tabManager.activeTab?.webView ?: return
        webView.evaluateJavascript(
            "(function() { return document.documentElement.outerHTML; })();"
        ) { html ->
            val decoded = html
                ?.removeSurrounding("\"")
                ?.replace("\\n", "\n")
                ?.replace("\\t", "\t")
                ?.replace("\\\"", "\"")
                ?.replace("\\/", "/")
                ?.replace("\\", "\\")

            if (decoded != null) {
                val sourceTab = tabManager.createTab("about:blank")
                sourceTab.webView.loadDataWithBaseURL(
                    null,
                    """
                    <html>
                    <head>
                        <meta name="viewport" content="width=device-width, initial-scale=1">
                        <style>
                            body {
                                background: #1e1e2e;
                                color: #cdd6f4;
                                font-family: monospace;
                                font-size: 13px;
                                padding: 8px;
                                white-space: pre-wrap;
                                word-wrap: break-word;
                            }
                        </style>
                    </head>
                    <body></body>
                    <script>
                        document.body.textContent = ${android.util.Base64.encodeToString(
                            decoded.toByteArray(), android.util.Base64.NO_WRAP
                        ).let { "atob('$it')" }};
                    </script>
                    </html>
                    """.trimIndent(),
                    "text/html",
                    "UTF-8",
                    null
                )
                sourceTab.title = "Source: ${webView.url}"
            }
        }
    }

    // ─── Menu ────────────────────────────────────────────

    private fun showMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.main_menu, popup.menu)
        popup.menu.add(0, 0x484D, 0, "Choose Overrides Folder")

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                0x484D -> {
                    openOverridesFolderPicker()
                    true
                }
                R.id.menu_new_tab -> {
                    tabManager.createTab("about:blank")
                    if (!isTabStripVisible) toggleTabStrip()
                    true
                }
                R.id.menu_devtools -> {
                    toggleDevTools()
                    true
                }
                R.id.menu_view_source -> {
                    viewPageSource()
                    true
                }
                R.id.menu_find_in_page -> {
                    showFindBar()
                    true
                }
                R.id.menu_dock_bottom -> {
                    dockMode = DockMode.BOTTOM
                    if (isDevToolsVisible) { hideDevTools(); showDevTools() }
                    true
                }
                R.id.menu_dock_right -> {
                    dockMode = DockMode.RIGHT
                    if (isDevToolsVisible) { hideDevTools(); showDevTools() }
                    true
                }
                R.id.menu_inspect -> {
                    sendInspectCommand()
                    true
                }
                R.id.menu_close_tab -> {
                    tabManager.closeCurrentTab()
                    true
                }
                R.id.menu_settings -> {
                    startActivity(Intent(this, SettingsActivity::class.java))
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    // ─── Lifecycle ───────────────────────────────────────

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            findBar.visibility == View.VISIBLE -> hideFindBar()
            isDevToolsVisible -> hideDevTools()
            tabManager.activeTab?.webView?.canGoBack() == true -> {
                tabManager.activeTab?.webView?.goBack()
            }
            else -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cdpBridge?.stop()
        devToolsServer?.stop()
        devtoolsWebView.destroy()
        tabManager.destroyAll()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isDevToolsVisible) {
            dockMode = if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                DockMode.RIGHT
            } else {
                DockMode.BOTTOM
            }
            hideDevTools()
            showDevTools()
        }
    }

    override fun onResume() {
        super.onResume()
        applySettings()
    }

    private fun applySettings() {
        val jsEnabled = prefs.getBoolean("javascript_enabled", true)
        val blockImages = prefs.getBoolean("block_images", false)
        val customUa = prefs.getString("custom_user_agent", "") ?: ""

        tabManager.allTabs.forEach { tab ->
            tab.webView.settings.javaScriptEnabled = jsEnabled
            tab.webView.settings.blockNetworkImage = blockImages
            if (customUa.isNotBlank()) {
                tab.webView.settings.userAgentString = customUa
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.dataString?.let { url ->
            tabManager.createTab(url)
        }
    }

    /**
     * Resolve a site resource to the matching file in the selected Overrides tree.
     * Expected layout: <selected folder>/<host>/<URL path>.
     */
    private fun overrideResponseForUrl(rawUrl: String): WebResourceResponse? {
        if (!overridesEnabled) return null
        return try {
            val root = overridesRoot ?: return null
            val uri = Uri.parse(rawUrl)
            if (uri.scheme != "http" && uri.scheme != "https") return null
            val rawHost = uri.authority?.lowercase() ?: uri.host?.lowercase() ?: return null
            val host = rawHost.replace(Regex("[^a-zA-Z0-9._-]"), "_")

            val pathParts = uri.pathSegments
            if (pathParts.any { it == "." || it == ".." || it.contains("/") || it.contains("\\") }) {
                return null
            }
            val relativeParts = listOf(host) + if (pathParts.isEmpty()) {
                listOf("index.html")
            } else {
                pathParts
            }

            var document = root
            for (part in relativeParts) {
                document = document.findFile(part) ?: return null
            }
            if (!document.isFile) return null

            val fileName = document.name ?: relativeParts.last()
            val mimeType = when (fileName.substringAfterLast('.', "").lowercase()) {
                "html", "htm" -> "text/html"
                "css" -> "text/css"
                "js", "mjs" -> "application/javascript"
                "json", "map" -> "application/json"
                "svg" -> "image/svg+xml"
                "txt" -> "text/plain"
                "xml" -> "application/xml"
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "gif" -> "image/gif"
                "webp" -> "image/webp"
                "woff" -> "font/woff"
                "woff2" -> "font/woff2"
                else -> "application/octet-stream"
            }
            val textLike = mimeType.startsWith("text/") ||
                mimeType.contains("javascript") || mimeType.contains("json") ||
                mimeType.contains("xml") || mimeType.contains("svg")
            val input = contentResolver.openInputStream(document.uri) ?: return null
            Log.d(TAG, "Serving Overrides resource: $rawUrl -> ${relativeParts.joinToString("/")}")
            WebResourceResponse(mimeType, if (textLike) "UTF-8" else null, input)
        } catch (e: Exception) {
            Log.e(TAG, "Could not resolve Overrides resource: $rawUrl", e)
            null
        }
    }

    private fun openOverridesFolderPicker() {
        runOnUiThread {
            try {
                Log.i(TAG, "Launching Android SAF OpenDocumentTree picker for Overrides")
                overridesFolderLauncher.launch(null)
            } catch (error: Exception) {
                Log.e(TAG, "Unable to launch Overrides folder picker", error)
                Toast.makeText(this, "Cannot open folder picker: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    inner class OverridesBridge {
        @JavascriptInterface
        fun chooseFolder() {
            openOverridesFolderPicker()
        }

        @JavascriptInterface
        fun hasFolder(): Boolean = overridesRoot != null

        @JavascriptInterface
        fun getFolderName(): String = overridesRoot?.name ?: ""

        @JavascriptInterface
        fun getFolderUri(): String = prefs.getString(PREF_OVERRIDES_TREE_URI, "") ?: ""

        @JavascriptInterface
        fun list(path: String): String {
            val dir = resolve(path) ?: return "[]"
            val out = org.json.JSONArray()
            dir.listFiles().forEach {
                out.put(
                    org.json.JSONObject()
                        .put("name", it.name ?: "")
                        .put("directory", it.isDirectory)
                )
            }
            return out.toString()
        }

        // Text APIs are used by the DevTools editor. Keep the Base64 APIs below
        // for compatibility with callers that explicitly need binary-safe transfer.
        @JavascriptInterface
        fun readText(path: String): String {
            return try {
                val file = resolve(path) ?: return ""
                contentResolver.openInputStream(file.uri)?.bufferedReader(Charsets.UTF_8)?.use {
                    it.readText()
                } ?: ""
            } catch (e: Exception) {
                Log.e(TAG, "Overrides text read failed: $path", e)
                ""
            }
        }

        @JavascriptInterface
        fun writeText(path: String, text: String): Boolean {
            return try {
                val parts = safeParts(path)
                if (parts.isEmpty()) return false
                var dir = overridesRoot ?: return false
                for (part in parts.dropLast(1)) {
                    dir = dir.findFile(part)?.takeIf { it.isDirectory }
                        ?: dir.createDirectory(part)
                        ?: return false
                }
                val name = parts.last()
                val mime = when (name.substringAfterLast('.', "").lowercase()) {
                    "html", "htm" -> "text/html"
                    "css" -> "text/css"
                    "js", "mjs" -> "application/javascript"
                    "json", "map" -> "application/json"
                    "xml" -> "application/xml"
                    else -> "text/plain"
                }
                val file = dir.findFile(name)?.takeIf { it.isFile }
                    ?: dir.createFile(mime, name)
                    ?: return false
                contentResolver.openOutputStream(file.uri, "wt")?.bufferedWriter(Charsets.UTF_8)?.use {
                    it.write(text)
                } ?: return false
                true
            } catch (e: Exception) {
                Log.e(TAG, "Overrides text write failed: $path", e)
                false
            }
        }

        @JavascriptInterface
        fun setOverridesEnabled(enabled: Boolean) {
            overridesEnabled = enabled
            Log.i(TAG, "Overrides enabled: $enabled")
        }

        @JavascriptInterface
        fun reloadWithOverrides(enabled: Boolean) {
            overridesEnabled = enabled
            runOnUiThread {
                tabManager.activeTab?.webView?.reload()
            }
        }

        @JavascriptInterface
        fun readFile(path: String): String {
            return try {
                val file = resolve(path) ?: return ""
                contentResolver.openInputStream(file.uri)?.use {
                    Base64.encodeToString(it.readBytes(), Base64.NO_WRAP)
                } ?: ""
            } catch (e: Exception) {
                Log.e(TAG, "Overrides read failed: $path", e)
                ""
            }
        }

        @JavascriptInterface
        fun writeFile(path: String, base64: String): Boolean {
            return try {
                val parts = safeParts(path)
                if (parts.isEmpty()) return false
                var dir = overridesRoot ?: return false
                for (part in parts.dropLast(1)) {
                    dir = dir.findFile(part)?.takeIf { it.isDirectory }
                        ?: dir.createDirectory(part)
                        ?: return false
                }
                val name = parts.last()
                val file = dir.findFile(name)?.takeIf { it.isFile }
                    ?: dir.createFile("application/octet-stream", name)
                    ?: return false
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                contentResolver.openOutputStream(file.uri, "wt")?.use { it.write(bytes) }
                    ?: return false
                true
            } catch (e: Exception) {
                Log.e(TAG, "Overrides write failed: $path", e)
                false
            }
        }

        @JavascriptInterface
        fun deleteFile(path: String): Boolean {
            return try { resolve(path)?.delete() ?: false } catch (e: Exception) { false }
        }

        @JavascriptInterface
        fun createDirectory(path: String): Boolean {
            return try {
                var dir = overridesRoot ?: return false
                for (part in safeParts(path)) {
                    dir = dir.findFile(part)?.takeIf { it.isDirectory }
                        ?: dir.createDirectory(part)
                        ?: return false
                }
                true
            } catch (e: Exception) { false }
        }

        @JavascriptInterface
        fun renameFile(path: String, newName: String): Boolean {
            return try {
                if (newName.isBlank() || newName.contains("/") || newName.contains("\\")) return false
                val file = resolve(path) ?: return false
                DocumentsContract.renameDocument(contentResolver, file.uri, newName) != null
            } catch (e: Exception) { false }
        }

        private fun safeParts(path: String): List<String> {
            val parts = path.replace('\\', '/').split('/').filter { it.isNotBlank() }
            require(parts.none { it == "." || it == ".." })
            return parts
        }

        private fun resolve(path: String): DocumentFile? {
            var current = overridesRoot ?: return null
            for (part in safeParts(path)) current = current.findFile(part) ?: return null
            return current
        }
    }
}