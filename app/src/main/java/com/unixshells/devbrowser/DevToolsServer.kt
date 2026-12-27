package com.unixshells.devbrowser

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Local HTTP server that serves the Chrome DevTools frontend files
 * from the app's assets directory, and injects the Android SAF Overrides
 * bridge script so Sources > Overrides folder selection works inside WebView.
 */
class DevToolsServer(
    private val context: Context,
    port: Int = 9224
) : NanoHTTPD(port) {

    private val hasBundledAssets: Boolean by lazy {
        try {
            val files = context.assets.list(DEVTOOLS_ASSETS_PATH)
            files != null && files.isNotEmpty()
        } catch (e: IOException) {
            false
        }
    }

    override fun serve(session: IHTTPSession): Response {
        var uri = session.uri
        Log.d(TAG, "Request: $uri")

        if (uri == "/" || uri.isEmpty()) {
            uri = "/devtools_app.html"
        }

        if (uri == OVERRIDES_BRIDGE_PATH) {
            return newFixedLengthResponse(
                Response.Status.OK,
                "application/javascript; charset=utf-8",
                OVERRIDES_BRIDGE_JS
            )
        }

        if (hasBundledAssets) {
            return serveBundled(uri, session)
        }

        return serveHostedRedirect(uri, session)
    }

    private fun serveBundled(uri: String, @Suppress("UNUSED_PARAMETER") session: IHTTPSession): Response {
        val assetPath = "$DEVTOOLS_ASSETS_PATH${uri}"

        return try {
            val mimeType = getMimeType(uri)
            if (uri.endsWith(".html")) {
                val html = context.assets.open(assetPath).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                val injected = injectOverridesBridge(html)
                newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", injected)
            } else {
                val inputStream = context.assets.open(assetPath)
                newChunkedResponse(Response.Status.OK, mimeType, inputStream)
            }
        } catch (e: IOException) {
            try {
                val html = context.assets.open("$assetPath/index.html")
                    .bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                val injected = injectOverridesBridge(html)
                newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", injected)
            } catch (e2: IOException) {
                newFixedLengthResponse(
                    Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found: $uri"
                )
            }
        }
    }

    private fun injectOverridesBridge(html: String): String {
        val tag = """<script src="$OVERRIDES_BRIDGE_PATH"></script>"""
        if (html.contains(OVERRIDES_BRIDGE_PATH)) return html
        return when {
            html.contains("</head>", ignoreCase = true) ->
                html.replaceFirst(Regex("(?i)</head>"), "$tag\n</head>")
            html.contains("</body>", ignoreCase = true) ->
                html.replaceFirst(Regex("(?i)</body>"), "$tag\n</body>")
            else -> "$html\n$tag"
        }
    }

    companion object {
        private const val TAG = "DevToolsServer"
        private const val DEVTOOLS_ASSETS_PATH = "devtools_frontend"
        private const val OVERRIDES_BRIDGE_PATH = "/devbrowser_overrides_bridge.js"
        private const val HOSTED_DEVTOOLS_BASE =
            "https://chrome-devtools-frontend.appspot.com/serve/file/@main"

        private val OVERRIDES_BRIDGE_JS = """
            (function() {
                if (window.__devbrowserOverridesInstalled) return;
                window.__devbrowserOverridesInstalled = true;

                const BRIDGE_ID = 'devbrowser-overrides-bar';
                let currentFolderName = '';
                let currentEntries = [];

                function getBridge() {
                    return window.AndroidOverrides || null;
                }

                function triggerChooseFolder() {
                    const bridge = getBridge();
                    if (bridge && typeof bridge.chooseFolder === 'function') {
                        bridge.chooseFolder();
                        return true;
                    }
                    return false;
                }

                function safeList(path) {
                    const bridge = getBridge();
                    if (!bridge || typeof bridge.list !== 'function') return [];
                    try {
                        const raw = bridge.list(path || '');
                        const parsed = JSON.parse(raw || '[]');
                        return Array.isArray(parsed) ? parsed : [];
                    } catch (e) {
                        console.warn('Overrides list failed:', e);
                        return [];
                    }
                }

                function hookInspectorHost() {
                    const host = window.InspectorFrontendHost;
                    if (!host || host.__devbrowserHooked) return;
                    host.__devbrowserHooked = true;

                    const origAddFileSystem = typeof host.addFileSystem === 'function'
                        ? host.addFileSystem.bind(host)
                        : null;

                    host.addFileSystem = function(type) {
                        if (triggerChooseFolder()) return;
                        if (origAddFileSystem) return origAddFileSystem(type);
                    };
                }

                function ensureUiBar() {
                    if (document.getElementById(BRIDGE_ID)) return;
                    if (!document.body) return;

                    const bar = document.createElement('div');
                    bar.id = BRIDGE_ID;
                    bar.style.cssText = [
                        'position:fixed',
                        'right:10px',
                        'bottom:10px',
                        'z-index:2147483647',
                        'background:#1e1e2e',
                        'color:#cdd6f4',
                        'border:1px solid #45475a',
                        'border-radius:6px',
                        'padding:6px 10px',
                        'font-family:system-ui,-apple-system,sans-serif',
                        'font-size:12px',
                        'display:flex',
                        'align-items:center',
                        'gap:8px',
                        'box-shadow:0 4px 14px rgba(0,0,0,0.45)'
                    ].join(';');

                    const status = document.createElement('span');
                    status.id = BRIDGE_ID + '-status';
                    status.textContent = 'Overrides: None';

                    const pickBtn = document.createElement('button');
                    pickBtn.textContent = 'Select Folder';
                    pickBtn.style.cssText = 'background:#4fc3f7;color:#111;border:none;border-radius:4px;padding:4px 8px;font-weight:600;cursor:pointer;';
                    pickBtn.onclick = function() { triggerChooseFolder(); };

                    const toggleBtn = document.createElement('button');
                    toggleBtn.textContent = 'Files';
                    toggleBtn.style.cssText = 'background:#313244;color:#cdd6f4;border:none;border-radius:4px;padding:4px 8px;cursor:pointer;';

                    const panel = document.createElement('div');
                    panel.id = BRIDGE_ID + '-panel';
                    panel.style.cssText = 'display:none;position:fixed;right:10px;bottom:48px;z-index:2147483647;width:260px;max-height:220px;overflow:auto;background:#181825;color:#cdd6f4;border:1px solid #45475a;border-radius:6px;padding:8px;font-size:12px;';

                    toggleBtn.onclick = function() {
                        panel.style.display = panel.style.display === 'none' ? 'block' : 'none';
                        renderPanel();
                    };

                    bar.appendChild(status);
                    bar.appendChild(pickBtn);
                    bar.appendChild(toggleBtn);
                    document.body.appendChild(bar);
                    document.body.appendChild(panel);
                }

                function renderPanel() {
                    const panel = document.getElementById(BRIDGE_ID + '-panel');
                    if (!panel) return;
                    if (!currentEntries.length) {
                        panel.textContent = currentFolderName
                            ? 'Folder "' + currentFolderName + '" is empty or unreadable.'
                            : 'No overrides folder selected.';
                        return;
                    }
                    panel.innerHTML = currentEntries.map(function(item) {
                        const prefix = item.directory ? '[DIR] ' : '[FILE] ';
                        const name = String(item.name || '').replace(/[<>&]/g, '');
                        return '<div style="padding:3px 2px;border-bottom:1px solid #262637;">' + prefix + name + '</div>';
                    }).join('');
                }

                function refreshOverridesState(folderName) {
                    const bridge = getBridge();
                    const hasFolder = bridge && typeof bridge.hasFolder === 'function' ? bridge.hasFolder() : false;
                    currentFolderName = folderName || (bridge && typeof bridge.getFolderName === 'function' ? bridge.getFolderName() : '');
                    currentEntries = hasFolder ? safeList('') : [];

                    ensureUiBar();
                    const status = document.getElementById(BRIDGE_ID + '-status');
                    if (status) {
                        status.textContent = hasFolder
                            ? 'Overrides: ' + (currentFolderName || 'Selected') + ' (' + currentEntries.length + ')'
                            : 'Overrides: None';
                    }
                    renderPanel();
                }

                window.__androidOverridesFolderReady = function(folderName) {
                    refreshOverridesState(folderName);
                };

                // Intercept clicks on "Select folder" inside Sources > Overrides
                document.addEventListener('click', function(ev) {
                    const target = ev.target && ev.target.closest ? ev.target.closest('button,[role="button"],.add-folder-button,x-link') : null;
                    if (!target) return;
                    const label = (target.textContent || target.getAttribute('aria-label') || '').trim().toLowerCase();
                    if (label.includes('select folder') || label.includes('add folder')) {
                        if (triggerChooseFolder()) {
                            ev.preventDefault();
                            ev.stopPropagation();
                        }
                    }
                }, true);

                const hookTimer = setInterval(function() {
                    hookInspectorHost();
                    if (document.body) {
                        ensureUiBar();
                        refreshOverridesState(window.__androidOverridesFolderName || '');
                    }
                }, 800);

                setTimeout(function() { clearInterval(hookTimer); }, 30000);
            })();
        """.trimIndent()
    }

    private fun serveHostedRedirect(uri: String, session: IHTTPSession): Response {
        if (uri.endsWith(".html")) {
            val wsParam = session.parameters["ws"]?.firstOrNull() ?: ""
            val hostedUrl = "$HOSTED_DEVTOOLS_BASE${uri}" +
                if (wsParam.isNotEmpty()) "?ws=$wsParam" else ""

            val shimHtml = """
                <!DOCTYPE html>
                <html>
                <head>
                    <meta name="viewport" content="width=device-width, initial-scale=1">
                    <script src="$OVERRIDES_BRIDGE_PATH"></script>
                    <style>
                        body {
                            background: #1e1e2e;
                            color: #cdd6f4;
                            font-family: -apple-system, sans-serif;
                            display: flex;
                            align-items: center;
                            justify-content: center;
                            height: 100vh;
                            margin: 0;
                            text-align: center;
                        }
                        .container { padding: 20px; }
                        h2 { color: #4fc3f7; font-size: 18px; }
                        p { color: #888; font-size: 14px; line-height: 1.6; }
                        a { color: #4fc3f7; }
                        .loading { font-size: 24px; margin-bottom: 16px; }
                    </style>
                </head>
                <body>
                    <div class="container">
                        <div class="loading">&#x1f527;</div>
                        <h2>DevTools Frontend Not Bundled</h2>
                        <p>
                            Run the fetch script to bundle DevTools locally:<br>
                            <code>./scripts/fetch-devtools-frontend.sh</code>
                        </p>
                        <p>
                            Or use the hosted version:<br>
                            <a href="$hostedUrl">Open Hosted DevTools</a>
                        </p>
                        <p style="margin-top: 20px; font-size: 12px; color: #555;">
                            The hosted version requires internet access and may<br>
                            have CORS limitations with the local WebSocket proxy.
                        </p>
                    </div>
                </body>
                </html>
            """.trimIndent()

            return newFixedLengthResponse(Response.Status.OK, "text/html", shimHtml)
        }

        val redirect = newFixedLengthResponse(
            Response.Status.REDIRECT,
            MIME_PLAINTEXT,
            "Redirecting to hosted DevTools"
        )
        redirect.addHeader("Location", "$HOSTED_DEVTOOLS_BASE$uri")
        return redirect
    }

    private fun getMimeType(path: String): String {
        return when {
            path.endsWith(".html") -> "text/html"
            path.endsWith(".js") -> "application/javascript"
            path.endsWith(".mjs") -> "application/javascript"
            path.endsWith(".css") -> "text/css"
            path.endsWith(".json") -> "application/json"
            path.endsWith(".png") -> "image/png"
            path.endsWith(".svg") -> "image/svg+xml"
            path.endsWith(".gif") -> "image/gif"
            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
            path.endsWith(".woff") -> "font/woff"
            path.endsWith(".woff2") -> "font/woff2"
            path.endsWith(".ttf") -> "font/ttf"
            path.endsWith(".wasm") -> "application/wasm"
            path.endsWith(".map") -> "application/json"
            else -> "application/octet-stream"
        }
    }
}