package com.nada.app

import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import org.json.JSONArray
import java.net.URLDecoder

/**
 * A deliberate browser route to a free source that only answers a real browser.
 *
 * owlglance.com/report/<username> returns stories (640x1136), highlights and the
 * profile numbers, but its JSON API answers any non-browser client with
 * 403 {"error":"verify_required"} - checked from a plain HTTP client, with and
 * without browser headers. dumpor.io/v/<username> shows full-resolution stories
 * (1206x2144) and story videos, but the page is Phoenix LiveView: every JSON
 * path answers 406. Neither can be a silent data source for the app.
 *
 * So the page runs here, in a WebView, the way the user would open it himself.
 * The app only harvests the media URLs the page has already loaded and handed
 * out (owlglance signs them into /api/media?u=&e=&s= URLs, and those download
 * fine without cookies: verified 640x1136 JPEG and an mp4 story). Nothing is
 * bypassed and no check is solved by the app.
 */
class SourceWebActivity : Activity() {
    private lateinit var web: WebView
    private val handler = Handler(Looper.getMainLooper())
    private val harvested = mutableSetOf<String>()
    private var source = SOURCE_OWL
    private var username = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        source = intent.getStringExtra(EXTRA_SOURCE).orEmpty().ifBlank { SOURCE_OWL }
        username = intent.getStringExtra(EXTRA_USERNAME).orEmpty()
        val url = intent.getStringExtra(EXTRA_URL).orEmpty().ifBlank { pageFor(source, username) }
        val root = FrameLayout(this)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.userAgentString = USER_AGENT
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                super.onPageFinished(view, finishedUrl)
                // The page fills itself in after load; harvest twice, late enough
                // for the first render and again for the lazy media below it.
                handler.postDelayed({ harvest() }, FIRST_HARVEST_MS)
                handler.postDelayed({ harvest() }, SECOND_HARVEST_MS)
            }
        }
        web.addJavascriptInterface(PageBridge(), "NadaSource")
        web.setDownloadListener(DownloadListener { downloadUrl, userAgent, contentDisposition, mimeType, _ ->
            val host = runCatching { Uri.parse(downloadUrl).host.orEmpty() }.getOrDefault("")
            if (!allowedHost(host)) return@DownloadListener
            val name = URLUtil.guessFileName(downloadUrl, contentDisposition, mimeType)
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifBlank { "ig-save.bin" }
            enqueue(downloadUrl, name, mimeType, userAgent)
        })
        root.addView(
            web,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        setContentView(root)
        web.loadUrl(url)
    }

    private fun harvest() {
        web.evaluateJavascript(HARVEST_JS) { raw ->
            val urls = parseList(raw)
            val fresh = JSONArray()
            for (i in 0 until urls.length()) {
                val url = urls.optString(i)
                if (url.isBlank() || !harvested.add(url)) continue
                fresh.put(url)
            }
            if (fresh.length() > 0) StorySink.deliver(fresh, source, username)
        }
    }

    /** evaluateJavascript hands back a JSON-encoded string that itself holds JSON. */
    private fun parseList(raw: String?): JSONArray {
        val text = raw.orEmpty().trim()
        if (text.isBlank() || text == "null") return JSONArray()
        val inner = runCatching { JSONArray(text).optString(0) }.getOrElse { return JSONArray() }
        return runCatching { JSONArray(inner) }.getOrElse { JSONArray() }
    }

    private fun enqueue(url: String, name: String, mimeType: String?, userAgent: String?) {
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return
        val request = DownloadManager.Request(parsed)
            .addRequestHeader("User-Agent", userAgent ?: USER_AGENT)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            .setTitle(name)
        if (!mimeType.isNullOrBlank()) request.setMimeType(mimeType)
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        manager.enqueue(request)
        Toast.makeText(this, name, Toast.LENGTH_SHORT).show()
    }

    inner class PageBridge {
        @JavascriptInterface
        fun download(url: String, name: String) {
            val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
            if (!allowedHost(host)) return
            runOnUiThread {
                enqueue(url, name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "ig-save.bin" }, null, null)
            }
        }

        @JavascriptInterface
        fun harvestNow() {
            runOnUiThread { harvest() }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        runCatching { web.destroy() }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_USERNAME = "username"
        const val SOURCE_OWL = "owlglance"
        const val SOURCE_DUMPOR = "dumpor"
        private const val FIRST_HARVEST_MS = 4_000L
        private const val SECOND_HARVEST_MS = 9_000L
        const val HARVEST_UA =
            "Mozilla/5.0 (Linux; Android 13; SM-A525F) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        private const val USER_AGENT = HARVEST_UA

        fun allowedHost(host: String): Boolean = host == "owlglance.com" ||
            host.endsWith(".owlglance.com") ||
            host == "dumpor.io" ||
            host.endsWith(".dumpor.io")

        fun pageFor(source: String, username: String): String {
            val name = username.trim().trimStart('@')
            return if (source == SOURCE_DUMPOR) {
                "https://dumpor.io/v/$name"
            } else {
                "https://owlglance.com/report/$name"
            }
        }

        fun intent(context: Context, username: String, source: String): Intent =
            Intent(context, SourceWebActivity::class.java)
                .putExtra(EXTRA_USERNAME, username.trim().trimStart('@'))
                .putExtra(EXTRA_SOURCE, source)
                .putExtra(EXTRA_URL, pageFor(source, username))

        /**
         * Everything the page itself rendered: owlglance's signed /api/media
         * URLs, dumpor's CDN images, and any story video. Capped so a long page
         * cannot flood the bridge.
         */
        private const val HARVEST_JS = """(function(){try{
            var out=[],seen={};
            document.querySelectorAll('img,video,source').forEach(function(e){
                var u=e.currentSrc||e.src||'';
                if(!u)return;
                if(u.indexOf('/api/media?')<0&&u.indexOf('scontent')<0&&u.indexOf('.mp4')<0)return;
                if(seen[u])return;seen[u]=1;out.push(u);
            });
            return JSON.stringify(out.slice(0,40));
        }catch(e){return '[]'}})()"""
    }
}

/** Where a harvest lands. MainActivity installs the handler while it is alive. */
object StorySink {
    @Volatile
    var handler: ((JSONArray, String, String) -> Unit)? = null

    fun deliver(urls: JSONArray, source: String, username: String) {
        handler?.invoke(urls, source, username)
    }

    fun decode(value: String): String = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
}
