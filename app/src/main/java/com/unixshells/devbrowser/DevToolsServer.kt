package com.unixshells.devbrowser

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Local HTTP server that serves the Chrome DevTools frontend files
 * from the app's assets directory, and injects the Android SAF Overrides
 * bridge script so Sources > Overrides folder selection, tree browsing,
 * file editing, saving (Ctrl+S), and reload overrides (Ctrl+Shift+R) work.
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
                val html = context.assets.open("${assetPath}/index.html")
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
                const state = {
                    hasFolder: false,
                    folderName: '',
                    expandedDirs: new Set(['']),
                    activeFilePath: '',
                    activeFileContent: '',
                    lastSelectedUrl: '',
                    pendingOverrideUrl: '',
                    overridesEnabled: false
                };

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

                function safeReadFile(path) {
                    const bridge = getBridge();
                    if (!bridge) return null;
                    try {
                        if (typeof bridge.readText === 'function') {
                            return bridge.readText(path);
                        }
                        if (typeof bridge.readFile === 'function') {
                            return bridge.readFile(path);
                        }
                    } catch (e) {
                        console.warn('Overrides read failed:', e);
                    }
                    return null;
                }

                function safeWriteFile(path, content) {
                    const bridge = getBridge();
                    if (!bridge) return false;
                    try {
                        if (typeof bridge.writeText === 'function') {
                            return Boolean(bridge.writeText(path, content));
                        }
                        if (typeof bridge.writeFile === 'function') {
                            return Boolean(bridge.writeFile(path, content));
                        }
                        if (typeof bridge.saveFile === 'function') {
                            return Boolean(bridge.saveFile(path, content));
                        }
                    } catch (e) {
                        console.warn('Overrides write failed:', e);
                    }
                    return false;
                }

                function notifyOverridesReload(forceOverride) {
                    const bridge = getBridge();
                    state.overridesEnabled = Boolean(forceOverride);
                    try {
                        if (bridge && typeof bridge.setOverridesEnabled === 'function') {
                            bridge.setOverridesEnabled(state.overridesEnabled);
                        }
                        if (bridge && typeof bridge.reloadWithOverrides === 'function') {
                            bridge.reloadWithOverrides(state.overridesEnabled);
                        }
                    } catch (e) {
                        console.warn('Overrides reload notify failed:', e);
                    }
                }

                function urlToOverrideRelativePath(rawUrl) {
                    try {
                        const u = new URL(rawUrl);
                        const rawParts = (u.pathname || '/').split('/').filter(Boolean);
                        const cleanParts = rawParts.map(function(part) {
                            try { return decodeURIComponent(part); }
                            catch (_) { return part; }
                        });
                        const cleanPath = cleanParts.join('/') || 'index.html';
                        const safeHost = u.host.replace(/[^a-zA-Z0-9._-]/g, '_');
                        return safeHost + '/' + cleanPath;
                    } catch (e) {
                        return String(rawUrl || 'override_file').replace(/[^a-zA-Z0-9._-\/]/g, '_');
                    }
                }

                function hideNativeSelectFolderButtons() {
                    if (!state.hasFolder) return;
                    const candidates = document.querySelectorAll('button,[role="button"],.add-folder-button,x-link,label');
                    candidates.forEach(function(el) {
                        if (el.closest && el.closest('#' + BRIDGE_ID)) return;
                        const text = (el.textContent || el.getAttribute('aria-label') || '').trim().toLowerCase();
                        if (text === 'select folder' || text === 'add folder' || text.includes('select folder')) {
                            el.style.setProperty('display', 'none', 'important');
                            el.setAttribute('data-devbrowser-hidden', '1');
                        }
                    });
                }

                function hookInspectorHost() {
                    const host = window.InspectorFrontendHost;
                    if (!host || host.__devbrowserHooked) return;
                    host.__devbrowserHooked = true;

                    const origAddFileSystem = typeof host.addFileSystem === 'function'
                        ? host.addFileSystem.bind(host)
                        : null;

                    host.addFileSystem = function(type) {
                        if (state.hasFolder) {
                            refreshOverridesState(state.folderName);
                            return;
                        }
                        if (triggerChooseFolder()) return;
                        if (origAddFileSystem) return origAddFileSystem(type);
                    };

                    const origEvents = host.events;
                    if (origEvents && typeof origEvents.addEventListener === 'function') {
                        try {
                            origEvents.addEventListener('fileSystemsLoaded', function() {
                                hideNativeSelectFolderButtons();
                            });
                        } catch (_) {}
                    }
                }

                function ensureUiBar() {
                    if (!document.body) return;

                    let bar = document.getElementById(BRIDGE_ID);
                    if (!bar) {
                        bar = document.createElement('div');
                        bar.id = BRIDGE_ID;
                        bar.style.cssText = [
                            'position:fixed',
                            'right:10px',
                            'bottom:10px',
                            'z-index:2147483647',
                            'background:#1e1e2e',
                            'color:#cdd6f4',
                            'border:1px solid #45475a',
                            'border-radius:8px',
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
                        pickBtn.id = BRIDGE_ID + '-pick';
                        pickBtn.textContent = 'Select Folder';
                        pickBtn.style.cssText = 'background:#4fc3f7;color:#111;border:none;border-radius:4px;padding:4px 8px;font-weight:600;cursor:pointer;';
                        pickBtn.onclick = function() { triggerChooseFolder(); };

                        const toggleBtn = document.createElement('button');
                        toggleBtn.id = BRIDGE_ID + '-toggle';
                        toggleBtn.textContent = 'Files';
                        toggleBtn.style.cssText = 'background:#313244;color:#cdd6f4;border:none;border-radius:4px;padding:4px 8px;cursor:pointer;';

                        const panel = document.createElement('div');
                        panel.id = BRIDGE_ID + '-panel';
                        panel.style.cssText = [
                            'display:none',
                            'position:fixed',
                            'right:10px',
                            'bottom:48px',
                            'z-index:2147483647',
                            'width:310px',
                            'max-height:360px',
                            'overflow:auto',
                            'background:#181825',
                            'color:#cdd6f4',
                            'border:1px solid #45475a',
                            'border-radius:8px',
                            'padding:8px',
                            'font-size:12px',
                            'box-shadow:0 8px 24px rgba(0,0,0,0.55)'
                        ].join(';');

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

                    const pickBtn = document.getElementById(BRIDGE_ID + '-pick');
                    if (pickBtn) {
                        // (1) Hide Select Folder button once a folder is chosen
                        pickBtn.style.display = state.hasFolder ? 'none' : 'inline-block';
                    }
                }

                function buildTreeHtml(relPath, depth) {
                    const entries = safeList(relPath);
                    if (!entries.length) {
                        return depth === 0
                            ? '<div style="color:#7f849c;padding:6px;">Folder is empty.</div>'
                            : '';
                    }

                    // Sort: directories first, then files
                    entries.sort(function(a, b) {
                        if (Boolean(a.directory) !== Boolean(b.directory)) {
                            return a.directory ? -1 : 1;
                        }
                        return String(a.name || '').localeCompare(String(b.name || ''));
                    });

                    return entries.map(function(item) {
                        const name = String(item.name || '');
                        const itemPath = relPath ? (relPath + '/' + name) : name;
                        const pad = 6 + depth * 14;

                        if (item.directory) {
                            const isOpen = state.expandedDirs.has(itemPath);
                            const arrow = isOpen ? '▾' : '▸';
                            const childrenHtml = isOpen ? buildTreeHtml(itemPath, depth + 1) : '';
                            return (
                                '<div>' +
                                    '<div data-dir="' + encodeURIComponent(itemPath) + '" ' +
                                         'style="padding:4px 6px 4px ' + pad + 'px;cursor:pointer;border-radius:4px;user-select:none;color:#89b4fa;">' +
                                        arrow + ' 📁 ' + escapeHtml(name) +
                                    '</div>' +
                                    childrenHtml +
                                '</div>'
                            );
                        } else {
                            const active = state.activeFilePath === itemPath;
                            return (
                                '<div data-file="' + encodeURIComponent(itemPath) + '" ' +
                                     'style="padding:4px 6px 4px ' + pad + 'px;cursor:pointer;border-radius:4px;' +
                                            'background:' + (active ? '#313244' : 'transparent') + ';' +
                                            'color:' + (active ? '#a6e3a1' : '#cdd6f4') + ';">' +
                                    '📄 ' + escapeHtml(name) +
                                '</div>'
                            );
                        }
                    }).join('');
                }

                function escapeHtml(str) {
                    return String(str)
                        .replace(/&/g, '&amp;')
                        .replace(/</g, '&lt;')
                        .replace(/>/g, '&gt;')
                        .replace(/"/g, '&quot;');
                }

                function openFileInEditor(filePath) {
                    const content = safeReadFile(filePath);
                    state.activeFilePath = filePath;
                    state.activeFileContent = content !== null ? String(content) : '';

                    const panel = document.getElementById(BRIDGE_ID + '-panel');
                    if (!panel) return;
                    panel.style.display = 'block';
                    renderPanel();
                }

                function renderPanel() {
                    const panel = document.getElementById(BRIDGE_ID + '-panel');
                    if (!panel) return;

                    if (!state.hasFolder) {
                        panel.innerHTML = '<div style="color:#7f849c;padding:6px;">No overrides folder selected.</div>';
                        return;
                    }

                    const header =
                        '<div style="display:flex;justify-content:space-between;align-items:center;padding-bottom:6px;margin-bottom:6px;border-bottom:1px solid #313244;">' +
                            '<strong style="color:#f5e0dc;">📁 ' + escapeHtml(state.folderName || 'Overrides') + '</strong>' +
                            '<span style="font-size:11px;color:#a6e3a1;">' + (state.overridesEnabled ? 'OVERRIDE ON' : 'READY') + '</span>' +
                        '</div>';

                    const treeHtml = '<div id="' + BRIDGE_ID + '-tree">' + buildTreeHtml('', 0) + '</div>';

                    const editorHtml = state.activeFilePath
                        ? (
                            '<div style="margin-top:8px;padding-top:8px;border-top:1px solid #313244;">' +
                                '<div style="font-size:11px;color:#94e2d5;margin-bottom:4px;">Editing: ' + escapeHtml(state.activeFilePath) + '</div>' +
                                '<textarea id="' + BRIDGE_ID + '-editor" style="width:100%;height:120px;background:#11111b;color:#cdd6f4;border:1px solid #45475a;border-radius:4px;padding:6px;font-family:monospace;font-size:11px;box-sizing:border-box;">' +
                                    escapeHtml(state.activeFileContent) +
                                '</textarea>' +
                                '<div style="display:flex;gap:6px;margin-top:6px;">' +
                                    '<button id="' + BRIDGE_ID + '-save" style="background:#a6e3a1;color:#111;border:none;border-radius:4px;padding:4px 8px;font-weight:600;cursor:pointer;">Save (Ctrl+S)</button>' +
                                    '<button id="' + BRIDGE_ID + '-apply" style="background:#f9e2af;color:#111;border:none;border-radius:4px;padding:4px 8px;font-weight:600;cursor:pointer;">Apply (Ctrl+Shift+R)</button>' +
                                '</div>' +
                            '</div>'
                        )
                        : '';

                    panel.innerHTML = header + treeHtml + editorHtml;

                    panel.querySelectorAll('[data-dir]').forEach(function(el) {
                        el.onclick = function() {
                            const dir = decodeURIComponent(el.getAttribute('data-dir') || '');
                            if (state.expandedDirs.has(dir)) state.expandedDirs.delete(dir);
                            else state.expandedDirs.add(dir);
                            renderPanel();
                        };
                    });

                    panel.querySelectorAll('[data-file]').forEach(function(el) {
                        el.onclick = function() {
                            const file = decodeURIComponent(el.getAttribute('data-file') || '');
                            openFileInEditor(file);
                        };
                    });

                    const saveBtn = document.getElementById(BRIDGE_ID + '-save');
                    if (saveBtn) {
                        saveBtn.onclick = function() { saveActiveFile(); };
                    }

                    const applyBtn = document.getElementById(BRIDGE_ID + '-apply');
                    if (applyBtn) {
                        applyBtn.onclick = function() {
                            if (saveActiveFile()) {
                                notifyOverridesReload(true);
                            }
                        };
                    }
                }

                function saveActiveFile() {
                    if (!state.activeFilePath) return false;
                    const editor = document.getElementById(BRIDGE_ID + '-editor');
                    const content = editor ? editor.value : state.activeFileContent;
                    const ok = safeWriteFile(state.activeFilePath, content);
                    if (ok) {
                        state.activeFileContent = content;
                        const status = document.getElementById(BRIDGE_ID + '-status');
                        if (status) status.textContent = 'Saved: ' + state.activeFilePath;
                    }
                    return ok;
                }

                function handleOverrideContentForUrl(rawUrl, fallbackContent) {
                    // (3) Never ask for folder again if one is already selected
                    if (!state.hasFolder) {
                        state.pendingOverrideUrl = rawUrl || state.lastSelectedUrl || '';
                        triggerChooseFolder();
                        return;
                    }

                    const sourceUrl = rawUrl || state.lastSelectedUrl;
                    if (!sourceUrl || !/^https?:\/\//i.test(sourceUrl)) {
                        const status = document.getElementById(BRIDGE_ID + '-status');
                        if (status) status.textContent = 'Could not identify the selected resource URL';
                        return;
                    }

                    const relPath = urlToOverrideRelativePath(sourceUrl);
                    const parts = relPath.split('/');
                    parts.pop();
                    let acc = '';
                    parts.forEach(function(p) {
                        acc = acc ? (acc + '/' + p) : p;
                        state.expandedDirs.add(acc);
                    });

                    const writeAndOpen = function(text) {
                        if (!safeWriteFile(relPath, text || '')) {
                            const status = document.getElementById(BRIDGE_ID + '-status');
                            if (status) status.textContent = 'Could not save resource into Overrides folder';
                            return;
                        }
                        openFileInEditor(relPath);
                    };

                    if (typeof fallbackContent === 'string') {
                        writeAndOpen(fallbackContent);
                        return;
                    }

                    fetch(sourceUrl)
                        .then(function(response) {
                            if (!response.ok) throw new Error('HTTP ' + response.status);
                            return response.text();
                        })
                        .then(writeAndOpen)
                        .catch(function(error) {
                            console.warn('Could not load selected resource for override:', error);
                            const status = document.getElementById(BRIDGE_ID + '-status');
                            if (status) status.textContent = 'Could not load resource content (check CORS/access)';
                        });
                }

                function refreshOverridesState(folderName) {
                    const wasFolderSelected = state.hasFolder;
                    const bridge = getBridge();
                    state.hasFolder = bridge && typeof bridge.hasFolder === 'function' ? Boolean(bridge.hasFolder()) : false;
                    state.folderName = folderName || (bridge && typeof bridge.getFolderName === 'function' ? bridge.getFolderName() : '') || '';

                    ensureUiBar();
                    hideNativeSelectFolderButtons();

                    const status = document.getElementById(BRIDGE_ID + '-status');
                    if (status) {
                        status.textContent = state.hasFolder
                            ? 'Overrides: ' + (state.folderName || 'Selected')
                            : 'Overrides: None';
                    }

                    const panel = document.getElementById(BRIDGE_ID + '-panel');
                    if (panel && state.hasFolder && panel.style.display === 'none') {
                        panel.style.display = 'block';
                    }
                    renderPanel();

                    // Resume an Override content action after Android returns the selected folder.
                    if (!wasFolderSelected && state.hasFolder && state.pendingOverrideUrl) {
                        const pendingUrl = state.pendingOverrideUrl;
                        state.pendingOverrideUrl = '';
                        setTimeout(function() { handleOverrideContentForUrl(pendingUrl); }, 0);
                    }
                }

                window.__androidOverridesFolderReady = function(folderName) {
                    refreshOverridesState(folderName);
                };

                // Track selected URLs & intercept "Override content" clicks.
                // composedPath also sees controls rendered inside DevTools shadow roots.
                document.addEventListener('click', function(ev) {
                    const path = typeof ev.composedPath === 'function' ? ev.composedPath() : [ev.target];
                    const elements = path.filter(function(node) { return node && node.nodeType === 1; });
                    const target = elements.find(function(node) {
                        return node.matches && node.matches('button,[role="button"],.add-folder-button,x-link,.tree-outline-item,[aria-label]');
                    }) || (ev.target && ev.target.closest ? ev.target.closest('button,[role="button"],.add-folder-button,x-link,.tree-outline-item,[aria-label]') : null);
                    if (!target) return;

                    // Look through the clicked DevTools item and its ancestors for a resource URL.
                    let clickedUrl = '';
                    for (let i = 0; i < elements.length && !clickedUrl; i++) {
                        const node = elements[i];
                        const candidates = ['data-url', 'data-href', 'href', 'title', 'aria-label'];
                        for (let j = 0; j < candidates.length; j++) {
                            const value = node.getAttribute && node.getAttribute(candidates[j]);
                            if (value && /^https?:\/\//i.test(value)) {
                                clickedUrl = value;
                                break;
                            }
                        }
                    }
                    if (clickedUrl) state.lastSelectedUrl = clickedUrl;

                    const label = (target.textContent || target.getAttribute('aria-label') || '').trim().toLowerCase();

                    if (label.includes('override content')) {
                        ev.preventDefault();
                        ev.stopPropagation();
                        handleOverrideContentForUrl(state.lastSelectedUrl);
                        return;
                    }

                    if (label.includes('select folder') || label.includes('add folder')) {
                        if (state.hasFolder) {
                            ev.preventDefault();
                            ev.stopPropagation();
                            refreshOverridesState(state.folderName);
                            return;
                        }
                        if (triggerChooseFolder()) {
                            ev.preventDefault();
                            ev.stopPropagation();
                        }
                    }
                }, true);

                // (4) Ctrl+S (save) and Ctrl+Shift+R (reload with overrides)
                window.addEventListener('keydown', function(ev) {
                    const isMod = ev.ctrlKey || ev.metaKey;
                    if (!isMod) return;

                    const key = (ev.key || '').toLowerCase();
                    if (key === 's' && !ev.shiftKey) {
                        if (state.activeFilePath) {
                            ev.preventDefault();
                            ev.stopPropagation();
                            saveActiveFile();
                        }
                    } else if (key === 'r' && ev.shiftKey) {
                        ev.preventDefault();
                        ev.stopPropagation();
                        if (state.activeFilePath && !saveActiveFile()) return;
                        notifyOverridesReload(true);
                    }
                }, true);

                const hookTimer = setInterval(function() {
                    hookInspectorHost();
                    if (document.body) {
                        ensureUiBar();
                        if (!state.hasFolder) {
                            const bridge = getBridge();
                            if (bridge && typeof bridge.hasFolder === 'function' && bridge.hasFolder()) {
                                refreshOverridesState(window.__androidOverridesFolderName || '');
                            }
                        } else {
                            hideNativeSelectFolderButtons();
                        }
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