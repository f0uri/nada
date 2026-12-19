package com.nada.app

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.os.Build
import android.provider.Settings
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private lateinit var authOverlay: View
    private lateinit var authWeb: WebView
    private lateinit var server: NadaServer
    private lateinit var adSlot: FrameLayout
    private val instagram = InstagramClient()
    private var banner: BannerAds? = null
    private var bannerFromJs = true
    private var pageReady = false
    private var pendingUrl: String? = null
    private var pendingStoryUserId: String = ""
    private var storyFetchBusy = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        web = findViewById(R.id.web)
        authOverlay = findViewById(R.id.authOverlay)
        authWeb = findViewById(R.id.authWeb)
        adSlot = findViewById(R.id.adSlot)

        server = NadaServer(this, instagram)
        runCatching { server.start() }
        Thread { instagram.warmSession() }.start()

        CookieManager.getInstance().setAcceptCookie(false)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)

        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.setDefaultFocusHighlightEnabled(false)
        web.isLongClickable = true
        web.setOnLongClickListener { view ->
            val type = (view as? WebView)?.hitTestResult?.type ?: WebView.HitTestResult.UNKNOWN_TYPE
            type != WebView.HitTestResult.EDIT_TEXT_TYPE
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false)
            // The UI is a fixed 402px-max design: fit the page to the screen
            // instead of rendering it wider than the display (1.72 — the
            // About page looked zoomed in, content cut off on the sides).
            useWideViewPort = true
            loadWithOverviewMode = true
            // System font scaling must not blow up the fixed layout.
            textZoom = 100
        }
        web.addJavascriptInterface(StoryBridge(), "NadaBridge")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageReady = true
                renderUpdateState(AppUpdateManager.get(this@MainActivity).hasUpdate())
                deliverPending()
                offerClipboard()
                applyBannerGate()
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val target = request?.url ?: return true
                val host = target.host.orEmpty()
                if (host == "127.0.0.1" || host == "localhost") return false
                val href = target.toString()
                val found = IgLinks.fromText(href)
                if (found.isNotBlank()) queueUrl(found)
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?,
            ): Boolean = false
        }
        web.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return@setDownloadListener
            val host = parsed.host.orEmpty()
            if (host != "127.0.0.1" && host != "localhost" && !SourceWebActivity.allowedHost(host)) {
                return@setDownloadListener
            }
            val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifBlank { "nada.bin" }
            val request = DownloadManager.Request(parsed)
                .setMimeType(mimeType)
                .addRequestHeader("User-Agent", userAgent)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                .setTitle(name)
            val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            manager.enqueue(request)
            Toast.makeText(this, name, Toast.LENGTH_SHORT).show()
        }
        setupAuthWeb()
        findViewById<Button>(R.id.authClose).setOnClickListener { closeStoryLogin() }
        web.loadUrl(NadaServer.BASE)
        acceptIncoming(intent)
        restoreBubble()
        web.postDelayed({ startBannerSafely() }, 700)
        web.postDelayed({
            if (!isFinishing && !isDestroyed) AppUpdateManager.get(this).check(this, manual = false)
        }, 1800)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (authOverlay.visibility == View.VISIBLE) {
                        closeStoryLogin()
                        return
                    }
                    if (web.canGoBack()) {
                        web.goBack()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            },
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupAuthWeb() {
        authWeb.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
            setSupportMultipleWindows(false)
        }
        authWeb.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (authOverlay.visibility != View.VISIBLE || storyFetchBusy) return
                val host = runCatching { Uri.parse(url.orEmpty()).host.orEmpty() }.getOrDefault("")
                if (!host.endsWith("instagram.com")) return
                val raw = CookieManager.getInstance().getCookie("https://www.instagram.com").orEmpty()
                if (!raw.contains("sessionid=")) return
                val session = keepSessionCookies(raw)
                if (session.isBlank() || pendingStoryUserId.isBlank()) return
                storyFetchBusy = true
                Thread {
                    val stories = try {
                        instagram.fetchStoriesOnce(pendingStoryUserId, session)
                    } catch (_: Exception) {
                        JSONArray()
                    }
                    runOnUiThread {
                        deliverStories(stories)
                        closeStoryLogin()
                    }
                }.start()
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val host = request?.url?.host.orEmpty()
                return !(host == "instagram.com" || host.endsWith(".instagram.com") || host.endsWith("facebook.com") || host.endsWith(".facebook.com"))
            }
        }
    }

    inner class StoryBridge {
        /**
         * Open one of the free sources that only answers a real browser.
         * owlglance (stories + highlights, 3 free lookups a day) and dumpor
         * (full-resolution stories) cannot be called from the app itself, so
         * the page runs in its own WebView and the app only takes the media
         * URLs the page has already loaded.
         */
        @JavascriptInterface
        fun openSource(username: String, source: String) {
            val name = username.trim().trimStart('@')
            if (name.isBlank()) return
            runOnUiThread {
                StorySink.handler = { urls, src, user ->
                    runOnUiThread { deliverStories(urls, src, user) }
                }
                runCatching { startActivity(SourceWebActivity.intent(this@MainActivity, name, source)) }
            }
        }

        @JavascriptInterface
        fun downloadUrl(url: String, name: String) {
            val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return
            val host = parsed.host.orEmpty()
            if (!SourceWebActivity.allowedHost(host)) return
            val fileName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "ig-save.bin" }
            runOnUiThread {
                val request = DownloadManager.Request(parsed)
                    .addRequestHeader("User-Agent", SourceWebActivity.HARVEST_UA)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                    .setTitle(fileName)
                val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                manager.enqueue(request)
                Toast.makeText(this@MainActivity, fileName, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun requestStories(userId: String, username: String) {
            val id = userId.filter { it.isDigit() }.take(20)
            if (id.isBlank()) return
            runOnUiThread { openStoryLogin(id) }
        }

        @JavascriptInterface
        fun setBubble(on: Boolean) {
            runOnUiThread { applyBubble(on) }
        }

        @JavascriptInterface
        fun isBubbleOn(): Boolean {
            return Prefs.bubbleOn(this@MainActivity) && Settings.canDrawOverlays(this@MainActivity)
        }

        @JavascriptInterface
        fun setBanner(on: Boolean) {
            runOnUiThread {
                bannerFromJs = on
                applyBannerGate()
            }
        }

        @JavascriptInterface
        fun apiKey(): String = if (::server.isInitialized) server.sessionKey else ""

        @JavascriptInterface
        fun openBattery() {
            runOnUiThread { askBattery() }
        }

        /** True only when the user opted in AND Android has the service enabled. */
        @JavascriptInterface
        fun isReelWatchOn(): Boolean {
            return Prefs.reelWatchOn(this@MainActivity) &&
                ReelWatchService.isServiceEnabled(this@MainActivity)
        }

        /**
         * The opt-in cannot be granted by the app: Android requires the user to
         * flip it in system accessibility settings, so we record the intent and
         * open that screen.
         */
        @JavascriptInterface
        fun setReelWatch(on: Boolean) {
            runOnUiThread { applyReelWatch(on) }
        }

        @JavascriptInterface
        fun openReelWatchSettings() {
            runOnUiThread { openAccessibilitySettings() }
        }

        /** Additive one-line evidence row; no clipboard or screen reads here. */
        @JavascriptInterface
        fun lastBubbleRun(): String = ReelWatchService.lastRunSummary(this@MainActivity)

        @JavascriptInterface
        fun shareBubbleRun() {
            runOnUiThread { shareLastBubbleRun() }
        }

        /** Additive one-line evidence row for listnr/CDN/store failures. */
        @JavascriptInterface
        fun lastDownloadRun(): String = QuickSaveService.lastRunSummary(this@MainActivity)

        @JavascriptInterface
        fun shareDownloadRun() {
            runOnUiThread { shareLastDownloadRun() }
        }

        /** One-line status for the check box; does not open any dialog. */
        @JavascriptInterface
        fun updateAvailable(): Boolean = AppUpdateManager.get(this@MainActivity).hasUpdate()

        @JavascriptInterface
        fun checkForUpdates() {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) AppUpdateManager.get(this@MainActivity).check(this@MainActivity, manual = true)
            }
        }
    }

    private fun askBattery() {
        if (Build.VERSION.SDK_INT < 23) return
        val uri = Uri.parse("package:$packageName")
        val asked = runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).setData(uri))
        }.isSuccess
        if (!asked) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun applyBubble(on: Boolean) {
        Prefs.setBubble(this, on)
        if (!on) {
            BubbleService.stop(this)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"),
                ),
            )
            return
        }
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 26)
        }
        if (Build.VERSION.SDK_INT < 29) {
            requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 27)
        }
        BubbleService.start(this)
    }

    /**
     * One-tap reel download opt-in. Turning it off is immediate and needs no
     * system screen; turning it on records the choice and hands the user to
     * Android's accessibility list, where only they can grant it.
     */
    private fun applyReelWatch(on: Boolean) {
        Prefs.setReelWatch(this, on)
        if (!on) {
            notifyReelWatch()
            return
        }
        if (!Prefs.bubbleOn(this)) {
            Toast.makeText(this, getString(R.string.bubble_hint), Toast.LENGTH_SHORT).show()
        }
        openAccessibilitySettings()
    }

    private fun openAccessibilitySettings() {
        val opened = runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.isSuccess
        if (!opened) {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
        Toast.makeText(this, getString(R.string.reel_watch_open_settings), Toast.LENGTH_LONG).show()
    }

    /**
     * Renders the update-check box as exactly one line:
     * "يوجد تحديث" or "لا يوجد تحديث". Nothing else goes in that box.
     */
    fun renderUpdateState(hasUpdate: Boolean) {
        if (!pageReady || !::web.isInitialized) return
        runCatching {
            web.evaluateJavascript(
                "window.nadaUpdateState && window.nadaUpdateState(${if (hasUpdate) "true" else "false"})",
                null,
            )
        }
    }

    /** Keeps the in-app card honest after the user returns from settings. */
    private fun notifyReelWatch() {
        if (!pageReady || !::web.isInitialized) return
        val on = Prefs.reelWatchOn(this) && ReelWatchService.isServiceEnabled(this)
        web.evaluateJavascript("window.nadaReelWatch && window.nadaReelWatch($on)", null)
    }

    /** Shares only the opt-in bubble diagnostic file, never screen content. */
    private fun shareLastBubbleRun() {
        val file = ReelWatchService.lastRunFile(this) ?: return
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.reel_watch_share_debug)))
        }
    }

    /** Shares only the last-download diagnostic file, never media bytes. */
    private fun shareLastDownloadRun() {
        val file = QuickSaveService.lastRunFile(this) ?: return
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.download_share_debug)))
        }
    }

    private fun restoreBubble() {
        if (Prefs.bubbleOn(this) && Settings.canDrawOverlays(this)) {
            BubbleService.start(this)
        }
    }

    private fun openStoryLogin(userId: String) {
        pendingStoryUserId = userId
        storyFetchBusy = false
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(authWeb, false)
        wipeWebCookies()
        authOverlay.visibility = View.VISIBLE
        applyBannerGate()
        authWeb.loadUrl("https://www.instagram.com/accounts/login/")
    }

    private fun closeStoryLogin() {
        pendingStoryUserId = ""
        storyFetchBusy = false
        wipeWebCookies()
        authWeb.stopLoading()
        authWeb.loadUrl("about:blank")
        authWeb.clearHistory()
        authWeb.clearCache(true)
        authWeb.clearFormData()
        CookieManager.getInstance().setAcceptCookie(false)
        authOverlay.visibility = View.GONE
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        applyBannerGate()
    }

    private fun wipeWebCookies() {
        val manager = CookieManager.getInstance()
        manager.removeAllCookies(null)
        manager.flush()
    }

    private fun keepSessionCookies(raw: String): String {
        return raw.split(';')
            .map { it.trim() }
            .filter { part ->
                val name = part.substringBefore('=').lowercase()
                name == "sessionid" || name == "ds_user_id" || name == "csrftoken"
            }
            .joinToString("; ")
    }

    private fun deliverStories(stories: JSONArray, source: String = "instagram", username: String = "") {
        if (!::web.isInitialized || !pageReady) return
        val payload = JSONObject()
            .put("source", source)
            .put("username", username)
            .put("items", stories)
        val quoted = JSONObject.quote(payload.toString())
        web.evaluateJavascript("window.nadaStoriesReady && window.nadaStoriesReady($quoted)", null)
    }

    override fun onResume() {
        super.onResume()
        runCatching { banner?.resume() }
        AppUpdateManager.get(this).resumePending(this)
        offerClipboard()
        notifyReelWatch()
    }

    override fun onPause() {
        runCatching { banner?.pause() }
        super.onPause()
    }

    private fun startBannerSafely() {
        if (banner != null || isFinishing || !::adSlot.isInitialized) return
        banner = runCatching {
            BannerAds(this, adSlot) { visible, height -> notifyBanner(visible, height) }
        }.getOrNull()
        runCatching { banner?.start() }
    }

    private fun applyBannerGate() {
        val authUp = ::authOverlay.isInitialized && authOverlay.visibility == View.VISIBLE
        runCatching { banner?.setAllowed(bannerFromJs && !authUp) }
    }

    private fun notifyBanner(visible: Boolean, heightCss: Int) {
        if (!pageReady || !::web.isInitialized) return
        web.evaluateJavascript(
            "window.nadaBanner && window.nadaBanner(${if (visible) "true" else "false"}, $heightCss)",
            null,
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptIncoming(intent)
    }

    private fun acceptIncoming(intent: Intent?) {
        if (intent == null) return
        val url = IgLinks.fromIntent(intent)
        val stream = IgLinks.streamFrom(intent)
        if (url.isNotBlank() || stream != null) {
            if (url.isNotBlank()) Prefs.setLastIgUrl(this, url)
            runCatching { QuickSaveService.start(this, url, stream) }
            return
        }
    }

    private fun offerClipboard() {
        if (!pageReady || !::web.isInitialized) return
        val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = runCatching { clip.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() }.getOrNull()
        val url = IgLinks.fromText(text.orEmpty())
        if (url.isBlank()) return
        web.evaluateJavascript("window.nadaOfferClip && window.nadaOfferClip(${JSONObject.quote(url)})", null)
    }

    private fun queueUrl(url: String?) {
        val clean = url?.trim().orEmpty()
        if (clean.isBlank()) return
        pendingUrl = clean
        Prefs.setLastIgUrl(this, clean)
        deliverPending()
    }

    private fun deliverPending() {
        val url = pendingUrl ?: return
        if (!pageReady || !::web.isInitialized) return
        val encoded = JSONObject.quote(url)
        web.evaluateJavascript("window.nadaOpen && window.nadaOpen($encoded)", null)
        pendingUrl = null
    }

    override fun onDestroy() {
        StorySink.handler = null
        AppUpdateManager.get(this).onHostDestroyed(this)
        banner?.destroy()
        banner = null
        if (::server.isInitialized) {
            server.stop()
        }
        wipeWebCookies()
        super.onDestroy()
    }

}
