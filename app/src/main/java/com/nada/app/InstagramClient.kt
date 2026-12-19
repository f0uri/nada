package com.nada.app

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Video media is resolved through ListnrService first; quicksave.my remains
 * the video fallback. For /p/ photo posts only, public post image metadata is
 * the final fallback after video/image resolvers fail. Profile metadata is a
 * separate feature and no media URL is extracted from profile/feed/story data.
 */
class InstagramClient {
    // The signing key lives in BuildConfig (NADA_IG_SECRET in CI), never in the source.
    private val secret = BuildConfig.IG_SECRET.toByteArray(StandardCharsets.UTF_8)
    private val cookieStore = mutableMapOf<String, Cookie>()
    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                cookies.forEach { cookieStore["${it.domain}|${it.name}"] = it }
            }

            override fun loadForRequest(url: HttpUrl): List<Cookie> =
                cookieStore.values.filter { it.matches(url) }
        })
        .build()
    private val redirectClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()
    private val postPageClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val downloadClient = client.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()
    private val listnr = ListnrService()
    private val quickSave = QuickSaveFallback()

    // Profile lookups are paced here, never in parallel: one at a time, about
    // six seconds apart (ten per minute). This is the app's own queue so that
    // searching one username after another does not burst Instagram.
    private val profileGate = Semaphore(1, true)
    @Volatile private var lastProfileStartMs: Long = 0L

    @Volatile private var csrf: String = ""

    fun resolve(rawUrl: String, diag: DownloadDiagnostics? = null): JSONObject {
        val url = expandIfNeeded(rawUrl)
        val shortcode = parseShortcode(url)
        val video = fetchMediaItem(shortcode, diag)
        if (!hostOk(video.url)) {
            diag?.note("resolved url host not allowed")
            diag?.cdnDetail = "host"
            throw ApiException(400, "host")
        }
        val thumb = video.thumb.takeIf { it.isNotBlank() && hostOk(it) }
        val media = JSONObject()
            .put("id", "1")
            .put("index", 1)
            .put("kind", "video")
            .put("quality", "original")
            .put("downloadUrl", video.url)
            .put("preview", thumb?.let { signUrl(it) } ?: JSONObject.NULL)
            .put("file", signUrl(video.url))
            .put("ext", "mp4")
        val kind = if (url.contains("/reel", ignoreCase = true)) "reel" else "video"
        return JSONObject()
            .put("ok", true)
            .put("shortcode", shortcode)
            .put("kind", kind)
            .put("taken_at", JSONObject.NULL)
            .put("likes", JSONObject.NULL)
            .put("comments", JSONObject.NULL)
            .put("caption", "")
            .put("owner", JSONObject()
                .put("username", "instagram")
                .put("name", "")
                .put("avatar", JSONObject.NULL))
            .put("media", JSONArray().put(media))
            .put("source", url)
    }

    /**
     * Both resolvers start together and the first usable answer wins; the
     * other is cancelled. One slow source no longer holds the whole request:
     * the race is bounded by RACE_BUDGET_MS. When both fail the listnr cause
     * is rethrown, as before.
     */
    private fun fetchMediaItem(shortcode: String, diag: DownloadDiagnostics?): ListnrService.Video {
        val postUrl = "https://www.instagram.com/reel/$shortcode/"
        val budgetMs = 9_000L
        val started = System.currentTimeMillis()
        val pool = Executors.newFixedThreadPool(2)
        val completion = ExecutorCompletionService<ListnrService.Video>(pool)
        val listnrFuture = completion.submit(Callable { listnr.resolve(postUrl, diag) })
        val quickFuture = completion.submit(Callable { quickSave.resolve(postUrl, diag) })
        var listnrError: ApiException? = null
        var quickError: ApiException? = null
        try {
            while (true) {
                val left = budgetMs - (System.currentTimeMillis() - started)
                if (left <= 0L) break
                val done = completion.poll(left, TimeUnit.MILLISECONDS) ?: break
                try {
                    val video = done.get()
                    val ms = System.currentTimeMillis() - started
                    if (done === quickFuture) {
                        diag?.viaQuickSave = true
                        diag?.note("quicksave won the race in ${ms} ms")
                    } else {
                        diag?.note("listnr won the race in ${ms} ms")
                    }
                    return video
                } catch (e: ExecutionException) {
                    val api = e.cause as? ApiException ?: ApiException(502, "upstream")
                    if (done === quickFuture) quickError = api else listnrError = api
                    diag?.note("resolver failed (${api.code}), waiting for the other")
                }
            }
        } finally {
            listnrFuture.cancel(true)
            quickFuture.cancel(true)
            pool.shutdownNow()
        }
        diag?.note("both resolvers failed or ran out of budget")
        throw listnrError ?: quickError ?: ApiException(504, "timeout")
    }

    fun prepareSave(rawUrl: String, diag: DownloadDiagnostics? = null): SaveBatch {
        val post = try {
            resolve(rawUrl, diag)
        } catch (videoError: ApiException) {
            if (!isPhotoPost(rawUrl)) throw videoError
            try {
                return prepareImageSave(rawUrl, diag)
            } catch (imageError: Exception) {
                diag?.note("video resolve failed (${videoError.code}); image resolve failed")
                throw imageError
            }
        }
        val media = post.optJSONArray("media") ?: JSONArray()
        val code = post.optString("shortcode").ifBlank { "post" }
        val files = mutableListOf<SaveFile>()
        for (i in 0 until media.length()) {
            val item = media.optJSONObject(i) ?: continue
            val token = item.optString("file")
            if (token.isBlank()) continue
            val remote = unsignUrl(token)
            val ext = item.optString("ext").ifBlank { "mp4" }
            val mime = item.optString("mime").ifBlank { "video/mp4" }
            files += SaveFile(remote, "instagram_${safeFilePart(code)}_${i + 1}.$ext", mime)
        }
        if (files.isEmpty()) {
            if (!isPhotoPost(rawUrl)) throw ApiException(404, "empty")
            return prepareImageSave(rawUrl, diag)
        }
        val kind = if (files.any { it.mime.startsWith("image/") }) "photo" else post.optString("kind")
        return SaveBatch("instagram", kind, files)
    }

    private fun isPhotoPost(rawUrl: String): Boolean {
        val normalized = runCatching { pageUrl(rawUrl) }.getOrDefault(rawUrl)
        val parts = normalized.toHttpUrlOrNull()?.encodedPath.orEmpty().split('/').filter { it.isNotBlank() }
        return parts.size >= 2 && parts[0].equals("p", ignoreCase = true) && SHORT_RE.matches(parts[1])
    }

    private fun prepareImageSave(rawUrl: String, diag: DownloadDiagnostics?): SaveBatch {
        diag?.begin(DownloadDiagnostics.STEP_IMAGE)
        val shortcode = parseShortcode(rawUrl)
        val postUrl = "https://www.instagram.com/p/$shortcode/"
        val file = try {
            val image = quickSave.resolveImage(postUrl, diag)
            if (!hostOk(image.url)) throw ApiException(400, "host")
            diag?.viaQuickSave = true
            SaveFile(image.url, "instagram_${safeFilePart(shortcode)}_1.${image.extension}", image.mime)
        } catch (quickSaveError: Exception) {
            val reason = (quickSaveError as? ApiException)?.code ?: quickSaveError.javaClass.simpleName
            diag?.note("quicksave image failed ($reason); trying public post metadata")
            resolvePublicPostImage(postUrl, shortcode, diag)
        }
        return SaveBatch("instagram", "photo", listOf(file))
    }

    private fun executePublicPostPage(rawUrl: String): okhttp3.Response {
        var current = rawUrl.toHttpUrlOrNull() ?: throw ApiException(400, "url")
        repeat(4) {
            if (!IgLinks.isFetchableIg(current.toString())) throw ApiException(400, "host")
            val request = Request.Builder()
                .url(current)
                .header("User-Agent", UA)
                .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "ar,en-US;q=0.8,en;q=0.6")
                .header("Referer", "https://www.instagram.com/")
                .get()
                .build()
            val response = postPageClient.newCall(request).execute()
            if (!response.isRedirect) return response
            val location = response.header("Location").orEmpty()
            val next = current.resolve(location)
            response.close()
            if (location.isBlank() || next == null || !IgLinks.isFetchableIg(next.toString())) {
                throw ApiException(404, "blocked")
            }
            current = next
        }
        throw ApiException(502, "upstream")
    }

    private fun resolvePublicPostImage(postUrl: String, shortcode: String, diag: DownloadDiagnostics?): SaveFile {
        try {
            executePublicPostPage(postUrl).use { response ->
                val code = response.code
                if (code == 429) {
                    diag?.imagePageDetail = "HTTP 429"
                    throw ApiException(429, "rate")
                }
                if (!response.isSuccessful) {
                    diag?.imagePageDetail = "HTTP $code"
                    throw ApiException(if (code == 404) 404 else 502, if (code == 404) "missing" else "upstream")
                }
                val landed = response.request.url
                val path = landed.encodedPath.lowercase(Locale.US)
                if (!IgLinks.isFetchableIg(landed.toString()) || IgLinks.shortcodeFrom(landed.toString()) != shortcode ||
                    path.contains("/accounts/login") || path.startsWith("/login")) {
                    diag?.imagePageDetail = "login or non-Instagram redirect"
                    throw ApiException(404, "blocked")
                }
                val body = response.body ?: run {
                    diag?.imagePageDetail = "empty response"
                    throw ApiException(404, "empty")
                }
                if (body.contentLength() > MAX_POST_HTML_BYTES) {
                    diag?.imagePageDetail = "page too large"
                    throw ApiException(502, "upstream")
                }
                val html = readBounded(body.byteStream(), MAX_POST_HTML_BYTES)
                val image = extractPublicImage(html)
                    ?: run {
                        diag?.imagePageDetail = "no allowed public image metadata"
                        throw ApiException(404, "empty")
                    }
                val imageUrl = image.url
                val extension = imageExtension(imageUrl)
                val mime = when (extension) {
                    "png" -> "image/png"
                    "webp" -> "image/webp"
                    else -> "image/jpeg"
                }
                diag?.imagePageDetail = "${image.source} selected"
                diag?.viaInstagramPage = true
                diag?.note("public post ${image.source} image accepted")
                return SaveFile(
                    imageUrl,
                    "instagram_${safeFilePart(shortcode)}_1.$extension",
                    mime,
                )
            }
        } catch (ex: ApiException) {
            if (diag?.imagePageDetail.isNullOrBlank()) diag?.imagePageDetail = ex.code
            throw ex
        } catch (ex: IOException) {
            val kind = DownloadDiagnostics.classify(ex)
            diag?.imagePageDetail = kind
            diag?.note("public post image page $kind")
            throw ApiException(502, "network")
        } catch (ex: Exception) {
            diag?.imagePageDetail = "error: ${ex.javaClass.simpleName}"
            throw ApiException(502, "upstream")
        }
    }

    private data class PublicImageCandidate(val url: String, val source: String)

    /** Prefer post-specific full media fields; Open Graph is only a last resort. */
    private fun extractPublicImage(html: String): PublicImageCandidate? {
        val displayUrl = Regex("\"display_url\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
            .find(html)?.groupValues?.get(1)?.let { unescapeJson(it) }.orEmpty()
        if (isSafeCdnImage(displayUrl)) return PublicImageCandidate(displayUrl, "display_url")

        val candidateArray = Regex("\"image_versions2\"\\s*:\\s*\\{\\s*\"candidates\"\\s*:\\s*\\[")
            .find(html)
        if (candidateArray != null) {
            val open = candidateArray.range.last
            val end = jsonArrayEnd(html, open)
            if (end != null) {
                val candidates = runCatching { JSONArray(html.substring(open, end + 1)) }.getOrNull()
                var bestUrl = ""
                var bestArea = -1L
                if (candidates != null) {
                    for (i in 0 until candidates.length()) {
                        val item = candidates.optJSONObject(i) ?: continue
                        val url = unescapeJson(item.optString("url"))
                        if (!isSafeCdnImage(url)) continue
                        val area = item.optLong("width", 0L).coerceAtLeast(0L) *
                            item.optLong("height", 0L).coerceAtLeast(0L)
                        if (area > bestArea) {
                            bestArea = area
                            bestUrl = url
                        }
                    }
                }
                if (bestUrl.isNotBlank()) return PublicImageCandidate(bestUrl, "image_versions2")
            }
        }

        val metaTags = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE).findAll(html)
        for (match in metaTags) {
            val tag = match.value
            val property = htmlAttribute(tag, "property") ?: htmlAttribute(tag, "name") ?: continue
            if (setOf("og:image", "og:image:url", "twitter:image").none { it.equals(property, ignoreCase = true) }) continue
            val content = htmlAttribute(tag, "content") ?: continue
            val url = unescapeJson(content)
            if (isSafeCdnImage(url)) return PublicImageCandidate(url, "og:image")
        }
        return null
    }

    private fun jsonArrayEnd(text: String, start: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
                continue
            }
            when (ch) {
                '"' -> inString = true
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return null
    }

    private fun htmlAttribute(tag: String, name: String): String? {
        val pattern = Regex("""(?:^|\s)$name\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
        val match = pattern.find(tag) ?: return null
        return (match.groupValues[1].ifBlank { match.groupValues[2] }.ifBlank { match.groupValues[3] })
            .let { decodeEntities(it).trim() }
    }

    private fun isSafeCdnImage(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.isHttps && parsed.port == 443 && parsed.username.isEmpty() && parsed.password.isEmpty() && hostOk(url)
    }

    private fun imageExtension(url: String): String {
        val path = url.toHttpUrlOrNull()?.encodedPath.orEmpty().lowercase(Locale.US)
        return when {
            path.endsWith(".png") -> "png"
            path.endsWith(".webp") -> "webp"
            else -> "jpg"
        }
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) throw ApiException(502, "upstream")
            output.write(buffer, 0, count)
        }
        return String(output.toByteArray(), StandardCharsets.UTF_8)
    }

    fun openMedia(token: String): MediaStream = pullFile(unsignUrl(token))

    /**
     * Downloads the CDN URL exactly as returned, including its signed query.
     * A transport failure or a 5xx is retried once with a fresh request, and
     * every outcome names its real cause (host/status/classified io error)
     * instead of dying as a generic network failure.
     */
    fun pullFile(remoteUrl: String, diag: DownloadDiagnostics? = null): MediaStream {
        if (!hostOk(remoteUrl)) {
            diag?.cdnDetail = "host"
            diag?.note("cdn host not allowed")
            throw ApiException(400, "host")
        }
        val host = runCatching { remoteUrl.toHttpUrlOrNull()?.host }.getOrNull().orEmpty().ifBlank { "?" }
        if (diag != null) diag.cdnHost = host
        val request = Request.Builder()
            .url(remoteUrl)
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .build()
        var attempt = 0
        while (true) {
            attempt++
            val response = try {
                downloadClient.newCall(request).execute()
            } catch (ex: java.io.IOException) {
                val kind = DownloadDiagnostics.classify(ex)
                diag?.note("cdn $kind (attempt $attempt): $host")
                if (attempt < MAX_CDN_ATTEMPTS) continue
                diag?.cdnDetail = "$kind ×$attempt"
                throw ApiException(502, "cdn")
            }
            if (response.isSuccessful) {
                diag?.note("cdn ok HTTP ${response.code} (attempt $attempt)")
                if (diag != null) diag.cdnDetail = "HTTP ${response.code}"
                return MediaStream(
                    response,
                    response.header("content-type") ?: "application/octet-stream",
                    remoteUrl,
                )
            }
            val code = response.code
            response.close()
            diag?.note("cdn HTTP $code (attempt $attempt): $host")
            if (diag != null) diag.cdnDetail = "HTTP $code"
            // Only a transient 5xx is worth one retry; 4xx will not change.
            if (attempt < MAX_CDN_ATTEMPTS && code >= 500) continue
            throw ApiException(if (code == 429) 429 else 502, if (code == 429) "rate" else "cdn")
        }
    }

    fun warmSession() {
        runCatching { ensureCsrf() }
    }

    fun pageUrl(raw: String): String = expandIfNeeded(raw)

    /** Share links are expanded using redirects only; no page media is scraped. */
    private fun expandIfNeeded(raw: String): String {
        var current = IgLinks.fromText(raw).ifBlank { raw.trim() }
        if (!IgLinks.isFetchableIg(current)) throw ApiException(400, "url")
        repeat(5) {
            IgLinks.shortcodeFrom(current)?.let { return current }
            if (!IgLinks.needsExpand(current)) return current
            val next = redirectClient.newCall(
                Request.Builder().url(current).header("User-Agent", UA).get().build(),
            ).execute().use { response ->
                if (!response.isRedirect) return@use ""
                val location = response.header("Location").orEmpty()
                current.toHttpUrlOrNull()?.resolve(location)?.toString().orEmpty()
            }
            if (next.isBlank()) return current
            current = IgLinks.fromText(next).ifBlank { next }
            if (!IgLinks.isFetchableIg(current)) throw ApiException(400, "url")
        }
        return current
    }

    private fun parseShortcode(raw: String): String {
        val text = raw.trim()
        if (SHORT_RE.matches(text)) return text
        IgLinks.shortcodeFrom(text)?.let { return it }
        throw ApiException(400, "url")
    }

    // Separate profile feature: metadata only, never a media-resolution source.
    //
    // Repeated username searches are queued and paced at PROFILE_MIN_GAP_MS so
    // the app itself never fires a burst. If Instagram still answers 429, the
    // lookup is retried once after PROFILE_RETRY_BACKOFF_MS; a second 429 keeps
    // the existing "rate" (slow down) message. The reel/download path does not
    // go through this gate.
    fun profile(raw: String): JSONObject {
        val username = parseUsername(raw)
        return pacedProfileLookup {
            try {
                profileOnce(username)
            } catch (ex: ApiException) {
                if (ex.status != 429) throw ex
                Thread.sleep(PROFILE_RETRY_BACKOFF_MS)
                profileOnce(username)
            }
        }
    }

    private fun <T> pacedProfileLookup(block: () -> T): T {
        profileGate.acquire()
        try {
            if (lastProfileStartMs > 0L) {
                val waitMs = PROFILE_MIN_GAP_MS - (System.currentTimeMillis() - lastProfileStartMs)
                if (waitMs > 0) Thread.sleep(waitMs)
            }
            lastProfileStartMs = System.currentTimeMillis()
            return block()
        } finally {
            profileGate.release()
        }
    }

    private fun profileOnce(username: String): JSONObject {
        val sources = listOf(
            "https://www.instagram.com/api/v1/users/web_profile_info/?username=$username",
            "https://i.instagram.com/api/v1/users/web_profile_info/?username=$username",
        )
        var user: JSONObject? = null
        for (url in sources) {
            val found = igGet(url, "https://www.instagram.com/$username/", mobile = url.contains("i.instagram.com"))
                ?.optJSONObject("data")?.optJSONObject("user")
            if (found != null && found.optString("username").isNotBlank()) {
                user = found
                break
            }
        }
        val resolved = user ?: profileUserFromHtml(username)
        val missingStats = user != null && listOf(
            "follower_count" to "edge_followed_by",
            "following_count" to "edge_follow",
            "media_count" to "edge_owner_to_timeline_media",
        ).any { (field, edge) ->
            resolved.isNull(field) && resolved.optJSONObject(edge)?.isNull("count") != false
        }
        if (user != null && (extractUserBio(resolved).isBlank() ||
                resolved.optString("full_name").isBlank() ||
                resolved.optString("id").isBlank() && resolved.optString("pk").isBlank() ||
                missingStats)) {
            runCatching { profileUserFromHtml(username) }.getOrNull()?.let { mergeProfileUser(resolved, it) }
        }
        resolved.put("full_name", normalizeProfileText(resolved.optString("full_name")))
        resolved.put("biography", extractUserBio(resolved))
        return attachPosts(packProfile(resolved), resolved)
    }

    fun morePosts(userId: String, cursor: String): JSONObject {
        val id = userId.filter { it.isDigit() }.take(20)
        if (id.isBlank()) throw ApiException(400, "user")
        val pair = fetchUserPosts(JSONObject().put("id", id).put("pk", id), cursor.take(300).ifBlank { null })
        return JSONObject().put("ok", true).put("posts", pair.first).put("cursor", pair.second)
    }

    /**
     * The Listnr contract covers reels/posts, not Instagram stories. Keep the
     * existing UI contract but never resolve story media from another server.
     */
    fun fetchStoriesOnce(userId: String, sessionCookie: String): JSONArray = JSONArray()

    private fun ensureCsrf(): String {
        if (csrf.isNotBlank()) {
            rememberCsrfCookie(csrf)
            return csrf
        }
        val request = Request.Builder()
            .url("https://www.instagram.com/")
            .header("User-Agent", UA)
            .header("Accept-Language", "ar,en-US;q=0.8,en;q=0.6")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ApiException(502, "session")
            csrf = cookieStore.values.firstOrNull { it.name == "csrftoken" }?.value.orEmpty()
            if (csrf.isBlank()) {
                val body = response.body?.string().orEmpty()
                csrf = Regex("\"csrf_token\":\"([^\"]+)\"").find(body)?.groupValues?.get(1).orEmpty()
            }
        }
        if (csrf.isBlank()) throw ApiException(502, "session")
        rememberCsrfCookie(csrf)
        return csrf
    }

    private fun rememberCsrfCookie(token: String) {
        if (token.isBlank()) return
        cookieStore["instagram.com|csrftoken"] = Cookie.Builder()
            .name("csrftoken").value(token).domain("instagram.com").path("/").build()
    }

    private fun igGet(url: String, referer: String, mobile: Boolean = false): JSONObject? {
        val token = runCatching { ensureCsrf() }.getOrNull() ?: return null
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", if (mobile) IG_MOBILE_UA else UA)
            .header("x-ig-app-id", if (mobile) IG_ANDROID_APP_ID else APP_ID)
            .header("x-csrftoken", token)
            .header("x-ig-www-claim", "0")
            .header("x-asbd-id", "359341")
            .header("x-requested-with", "XMLHttpRequest")
            .header("referer", referer)
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun parseUsername(raw: String): String {
        var text = raw.trim().trimStart('@')
        USER_PAGE_RE.find(text)?.let { text = it.groupValues[1] }
        text = text.trim().trim('/')
        if (text.lowercase(Locale.US) in RESERVED || !USER_RE.matches(text)) throw ApiException(400, "user")
        return text
    }

    /** Android's org.json returns the text "null" for a JSON null; never let that reach the UI. */
    private fun JSONObject.optText(key: String): String {
        val value = optString(key).trim()
        return if (value.equals("null", ignoreCase = true) || value.equals("undefined", ignoreCase = true)) "" else value
    }

    private fun profileCount(user: JSONObject, edgeKey: String, field: String): Any {
        val edgeCount = user.optJSONObject(edgeKey)?.opt("count")
        if ((edgeCount as? Number)?.toLong()?.let { it > 0L } == true) return edgeCount as Any
        val directCount = user.opt(field)
        if ((directCount as? Number)?.toLong()?.let { it > 0L } == true) return directCount as Any
        return JSONObject.NULL
    }

    private fun packProfile(user: JSONObject): JSONObject {
        var avatar = user.optText("profile_pic_url_hd").ifBlank { user.optText("profile_pic_url") }
        if (avatar.isBlank()) avatar = user.optJSONObject("hd_profile_pic_url_info")?.optString("url").orEmpty()
        avatar = avatar.replace("\\u0026", "&")
        val followers = profileCount(user, "edge_followed_by", "follower_count")
        val following = profileCount(user, "edge_follow", "following_count")
        val posts = profileCount(user, "edge_owner_to_timeline_media", "media_count")
        val links = JSONArray()
        val seenLinks = mutableSetOf<String>()
        user.optText("external_url").takeIf { it.isNotBlank() }?.let { url ->
            seenLinks.add(url)
            links.put(JSONObject().put("title", "").put("url", url))
        }
        user.optJSONArray("bio_links")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val url = item.optText("url")
                if (url.isBlank() || !seenLinks.add(url)) continue
                links.put(JSONObject().put("title", item.optText("title")).put("url", url))
            }
        }
        val accountType = when {
            user.optBoolean("is_business_account") -> "business"
            user.optBoolean("is_professional_account") -> "creator"
            else -> user.optText("account_type").lowercase(Locale.US)
                .takeIf { it in setOf("business", "creator", "personal") } ?: ""
        }
        val category = user.optText("category_name").ifBlank { user.optText("business_category_name") }
        return JSONObject()
            .put("ok", true)
            .put("username", user.optText("username"))
            .put("name", normalizeProfileText(user.optText("full_name")))
            .put("bio", extractUserBio(user))
            .put("private", user.opt("is_private") ?: JSONObject.NULL)
            .put("verified", user.opt("is_verified") ?: JSONObject.NULL)
            .put("account_type", accountType.ifBlank { JSONObject.NULL as Any })
            .put("category", category.ifBlank { JSONObject.NULL as Any })
            .put("bio_links", links)
            .put("followers", followers)
            .put("following", following)
            .put("post_count", posts)
            .put("avatar", if (avatar.isNotBlank() && hostOk(avatar)) signUrl(avatar) else JSONObject.NULL)
            .put("stories", JSONArray())
            .put("posts", user.optJSONArray("_page_posts") ?: JSONArray())
            .put("user_id", user.optString("id").ifBlank { user.optString("pk") })
            .put("cursor", "")
    }

    private fun attachPosts(profile: JSONObject, user: JSONObject): JSONObject {
        return try {
            val pair = fetchUserPosts(user, null)
            // The profile page already carries its preloaded posts; a failed feed
            // call must not wipe them.
            if (pair.first.length() > 0) profile.put("posts", pair.first).put("cursor", pair.second)
            profile
        } catch (_: Exception) {
            profile
        }
    }

    private fun fetchUserPosts(user: JSONObject, cursor: String?): Pair<JSONArray, String> {
        val posts = JSONArray()
        var next = ""
        val userId = user.optString("id").ifBlank { user.optString("pk") }.filter { it.isDigit() }.take(20)
        if (userId.isNotBlank()) {
            val q = buildString {
                append("count=18")
                if (!cursor.isNullOrBlank()) append("&max_id=").append(URLEncoder.encode(cursor, "UTF-8"))
            }
            val profileUrl = "https://www.instagram.com/${user.optString("username")}/"
            val data = igGet("https://www.instagram.com/api/v1/feed/user/$userId/?$q", profileUrl)
            val payload = data?.optJSONObject("data") ?: data
            val feed = payload?.optJSONObject("user") ?: payload
            val items = feed?.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) packGridItem(items.optJSONObject(i) ?: continue)?.let { posts.put(it) }
            if (feed?.optBoolean("more_available") == true) next = feed.optString("next_max_id")
        }
        if (posts.length() == 0) {
            val edges = user.optJSONObject("edge_owner_to_timeline_media")?.optJSONArray("edges") ?: JSONArray()
            for (i in 0 until edges.length()) {
                val node = edges.optJSONObject(i)?.optJSONObject("node") ?: edges.optJSONObject(i) ?: continue
                packGridItem(node)?.let { posts.put(it) }
            }
            val page = user.optJSONObject("edge_owner_to_timeline_media")?.optJSONObject("page_info")
            if (page?.optBoolean("has_next_page") == true) next = page.optString("end_cursor")
        }
        return posts to next
    }

    /** Grid thumbnails are metadata; opening any item still calls Listnr. */
    private fun packGridItem(node: JSONObject): JSONObject? {
        val shortcode = node.optString("code").ifBlank { node.optString("shortcode") }
        if (shortcode.isBlank()) return null
        val mediaType = node.optInt("media_type", -1)
        val product = node.optString("product_type").lowercase(Locale.US)
        val isVideo = node.optBoolean("is_video") || mediaType == 2
        val kind = when {
            product == "clips" -> "reel"
            mediaType == 8 || node.optJSONArray("carousel_media") != null -> "carousel"
            isVideo -> "video"
            else -> "photo"
        }
        val candidates = node.optJSONObject("image_versions2")?.optJSONArray("candidates")
        var preview = ""
        if (candidates != null) {
            for (i in 0 until candidates.length()) {
                val url = candidates.optJSONObject(i)?.optString("url").orEmpty()
                if (url.isNotBlank() && hostOk(url)) { preview = url; break }
            }
        }
        if (preview.isBlank()) preview = node.optString("display_url").ifBlank { node.optString("thumbnail_src") }
        return JSONObject()
            .put("shortcode", shortcode)
            .put("kind", kind)
            .put("preview", if (preview.isNotBlank() && hostOk(preview)) signUrl(preview) else JSONObject.NULL)
    }

    private fun profileUserFromHtml(username: String): JSONObject {
        // The mobile page is the source that works from a phone; the desktop page
        // is an optional enrichment that carries the embedded profile object.
        // A failed attempt must never replace a page that did answer.
        var best = ""
        var bestScore = 0
        val bodies = mutableListOf<String>()
        var hasPosts = false
        var rateLimited = false
        var lastBody = ""
        for (agent in listOf(UA, DESKTOP_UA)) {
            val request = Request.Builder()
                .url("https://www.instagram.com/$username/")
                .header("User-Agent", agent)
                .header("x-ig-app-id", APP_ID)
                .header("x-asbd-id", "359341")
                .header("Accept-Language", "ar,en-US;q=0.8,en;q=0.6")
                .header("referer", "https://www.instagram.com/")
                .build()
            try {
                client.newCall(request).execute().use { response ->
                    if (response.code == 429) {
                        rateLimited = true
                        return@use
                    }
                    if (!response.isSuccessful) return@use
                    val body = response.body?.string().orEmpty()
                    if (body.isBlank()) return@use
                    lastBody = body
                    bodies.add(body)
                    if (extractPagePosts(body).length() > 0) hasPosts = true
                    val score = when {
                        extractPageProfile(body) != null -> 3
                        profileMetaContent(decodeEntities(body), "og:title").isNotBlank() -> 2
                        else -> 0
                    }
                    if (score > bestScore) {
                        bestScore = score
                        best = body
                    }
                }
            } catch (_: IOException) {
                // Try the next user agent.
            }
            if (bestScore >= 3 && hasPosts) break
        }
        if (best.isBlank()) {
            if (rateLimited) throw ApiException(429, "rate")
            val wall = lastBody.isNotBlank() &&
                (lastBody.contains("/accounts/login") || lastBody.contains("Create an account or log in", ignoreCase = true))
            throw ApiException(404, if (wall) "blocked" else "missing")
        }
        val raw = best
        val embedded = extractPageProfile(raw)
        val html = decodeEntities(raw)
        val pic = profileMetaContent(html, "og:image")
        val title = profileMetaContent(html, "og:title")
        val desc = profileMetaContent(html, "og:description")
        val metaDesc = profileMetaContent(html, "description")
        val hd = Regex("\"profile_pic_url_hd\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
            .find(raw)?.groupValues?.get(1)?.let { normalizeProfileText(it) }.orEmpty()
        val userId = embedded?.optString("pk").orEmpty().ifBlank { extractHtmlProfileUserId(raw) }
        if (pic.isBlank() && hd.isBlank() && title.isBlank() && userId.isBlank() && embedded == null) {
            // Instagram answered with a login wall rather than a profile.
            if (raw.contains("/accounts/login") || raw.contains("Create an account or log in", ignoreCase = true)) {
                throw ApiException(404, "blocked")
            }
            throw ApiException(404, "missing")
        }
        val name = normalizeProfileText(title)
            .replace(Regex("""\s*[•·].*$"""), "")
            .replace(Regex("""\s*\(@?[^)]*\)\s*"""), "")
            .replace("Instagram photos and videos", "", ignoreCase = true).trim().ifBlank { username }
        val normalizedDesc = normalizeProfileText(desc)
        val counts = profileCounts(normalizedDesc)
        var bio = ""
        val candidates = listOf(
            embedded?.optString("biography").orEmpty(),
            extractHtmlProfileBio(raw, normalizedDesc),
        )
        for (candidate in candidates) {
            val text = candidate.trim()
            if (text.isNotEmpty() && !isGenericBio(text) && !isProfileStatsText(text)) {
                bio = text
                break
            }
        }
        // A count is only a count when it is positive: an absent or zero field
        // must never print 0 in the card. The page's share sentence is the
        // second source, and an unknown count stays hidden.
        fun pick(key: String, fallback: Any?): Any {
            val value = embedded?.opt(key)
            val direct = (value as? Number)?.toLong() ?: 0L
            if (direct > 0L) return value as Any
            val other = (fallback as? Number)?.toLong() ?: 0L
            if (other > 0L) return fallback as Any
            return JSONObject.NULL
        }
        val avatar = embedded?.optString("profile_pic_url").orEmpty().ifBlank { hd.ifBlank { pic } }
        return JSONObject()
            .put("username", embedded?.optString("username").orEmpty().ifBlank { username })
            .put("full_name", embedded?.optString("full_name").orEmpty().ifBlank { name })
            .put("biography", bio)
            .put("profile_pic_url_hd", avatar)
            .put("follower_count", pick("follower_count", counts.opt("followers")))
            .put("following_count", pick("following_count", counts.opt("following")))
            .put("media_count", pick("media_count", counts.opt("posts")))
            .put("is_private", embedded?.opt("is_private") ?: JSONObject.NULL)
            .put("is_verified", embedded?.opt("is_verified") ?: JSONObject.NULL)
            .put("external_url", embedded?.opt("external_url") ?: JSONObject.NULL)
            .put("category_name", embedded?.opt("category_name") ?: JSONObject.NULL)
            .put("is_business_account", embedded?.opt("is_business_account") ?: JSONObject.NULL)
            .put("is_professional_account", embedded?.opt("is_professional_account") ?: JSONObject.NULL)
            .put("bio_links", embedded?.optJSONArray("bio_links") ?: JSONArray())
            .put("_page_posts", mergePagePosts(if (bodies.isEmpty()) listOf(raw) else bodies))
            .put("id", userId)
            .put("pk", userId)
    }

    /** The profile object Instagram embeds in the logged-out profile page. */
    private fun extractPageProfile(html: String): JSONObject? {
        if (!html.contains("\"biography\"") && !html.contains("\"full_name\"")) return null
        fun text(key: String): String = Regex("\"$key\":\"((?:\\\\.|[^\"\\\\])*)\"")
            .find(html)?.groupValues?.get(1)?.let { unescapeJson(it) }.orEmpty()
        fun number(key: String): Long? = Regex("\"$key\":(\\d+)").find(html)?.groupValues?.get(1)?.toLongOrNull()
        fun flag(key: String): Boolean? = Regex("\"$key\":(true|false)").find(html)?.groupValues?.get(1)?.toBoolean()
        val links = JSONArray()
        Regex("\"bio_links\":\\[(.*?)\\]", RegexOption.DOT_MATCHES_ALL).find(html)?.let { block ->
            Regex("\\{([^{}]*)\\}").findAll(block.groupValues[1]).forEach { item ->
                val body = item.groupValues[1]
                val url = Regex("\"url\":\"((?:\\\\.|[^\"\\\\])*)\"").find(body)?.groupValues?.get(1)
                    ?.let { unescapeJson(it) }.orEmpty()
                if (url.startsWith("http")) {
                    val title = Regex("\"title\":\"((?:\\\\.|[^\"\\\\])*)\"").find(body)?.groupValues?.get(1)
                        ?.let { unescapeJson(it) }.orEmpty()
                    links.put(JSONObject().put("title", title).put("url", url))
                }
            }
        }
        return JSONObject()
            .put("username", text("username"))
            .put("full_name", text("full_name"))
            .put("biography", text("biography"))
            .put("profile_pic_url", text("profile_pic_url"))
            .put("is_private", flag("is_private") ?: JSONObject.NULL)
            .put("is_verified", flag("is_verified") ?: JSONObject.NULL)
            .put("follower_count", number("follower_count") ?: JSONObject.NULL)
            .put("following_count", number("following_count") ?: JSONObject.NULL)
            .put("media_count", number("media_count") ?: number("all_media_count") ?: JSONObject.NULL)
            .put("external_url", text("external_url").takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put("category_name", text("category_name").takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put("is_business_account", flag("is_business_account") ?: JSONObject.NULL)
            .put("is_professional_account", flag("is_professional_account") ?: JSONObject.NULL)
            .put("bio_links", links)
            .put("pk", text("pk").ifBlank { text("id") })
    }

    /** Grid items from the posts Instagram preloads on the profile page. */
    private fun extractPagePosts(html: String): JSONArray {
        val out = JSONArray()
        val seen = mutableSetOf<String>()
        for (chunk in Regex("\"__typename\":\"(?:XIGPolaris|GraphImage|GraphVideo|GraphSidecar)").split(html).drop(1)) {
            val code = Regex("\"code\":\"([A-Za-z0-9_-]{5,20})\"").find(chunk)?.groupValues?.get(1) ?: continue
            if (Regex("^[a-z]{2}_[A-Z]{2}$").matches(code)) continue
            if (!seen.add(code)) continue
            val mediaType = Regex("\"media_type\":(\\d+)").find(chunk)?.groupValues?.get(1)?.toIntOrNull()
            val product = Regex("\"product_type\":\"([a-z_]+)\"").find(chunk)?.groupValues?.get(1).orEmpty()
            val kind = when {
                product == "clips" || mediaType == 2 -> "reel"
                mediaType == 8 -> "carousel"
                else -> "photo"
            }
            val preview = (
                Regex("\"display_uri\":\"((?:\\\\.|[^\"\\\\])*)\"").find(chunk)
                    ?: Regex("\"display_url\":\"((?:\\\\.|[^\"\\\\])*)\"").find(chunk)
                )?.groupValues?.get(1)?.let { unescapeJson(it) }.orEmpty()
            val caption = Regex("\"caption\":\\{\"text\":\"((?:\\\\.|[^\"\\\\])*)\"").find(chunk)
                ?.groupValues?.get(1)?.let { unescapeJson(it) }?.trim()?.take(400).orEmpty()
            val files = Regex("\"carousel_media_count\":(\\d+)").find(chunk)?.groupValues?.get(1)?.toIntOrNull()
            out.put(
                JSONObject()
                    .put("shortcode", code)
                    .put("kind", kind)
                    .put("preview", if (preview.isNotBlank() && hostOk(preview)) signUrl(preview) else JSONObject.NULL)
                    .put("caption", caption)
                    .put("files", files ?: 1),
            )
        }
        return out
    }

    /** Union of the posts found on every page variant, first sighting wins. */
    private fun mergePagePosts(bodies: List<String>): JSONArray {
        val merged = JSONArray()
        val seen = mutableSetOf<String>()
        for (body in bodies) {
            val found = extractPagePosts(body)
            for (i in 0 until found.length()) {
                val item = found.optJSONObject(i) ?: continue
                val code = item.optString("shortcode")
                if (code.isBlank() || !seen.add(code)) continue
                merged.put(item)
            }
        }
        return merged
    }

    private fun profileMetaContent(html: String, propertyName: String): String {
        val tags = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE).findAll(html)
        for (match in tags) {
            val tag = match.value
            val property = htmlAttribute(tag, "property") ?: htmlAttribute(tag, "name") ?: continue
            if (!property.equals(propertyName, ignoreCase = true)) continue
            return htmlAttribute(tag, "content")?.let { normalizeProfileText(it) }.orEmpty()
        }
        return ""
    }

    private fun extractHtmlProfileUserId(raw: String): String {
        val patterns = listOf(
            Regex("\"profile_id\"\\s*:\\s*\"?(\\d+)\"?"),
            Regex("\"logging_page_id\"\\s*:\\s*\"profilePage_(\\d+)\""),
            Regex("profilePage_(\\d+)"),
            Regex("\"user_id\"\\s*:\\s*\"?(\\d+)\"?"),
            Regex("\"pk\"\\s*:\\s*\"?(\\d{5,})\"?"),
            Regex("\"username\"\\s*:\\s*\"[^\"]+\"\\s*,\\s*\"id\"\\s*:\\s*\"?(\\d{5,})\"?"),
        )
        return patterns.firstNotNullOfOrNull { it.find(raw)?.groupValues?.get(1) }.orEmpty()
    }

    private fun extractHtmlProfileBio(raw: String, description: String): String {
        for (key in listOf("biography", "raw_text")) {
            val value = Regex("\"$key\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                .find(raw)?.groupValues?.get(1)?.let { normalizeProfileText(it) }.orEmpty()
            if (value.isNotBlank() && !isProfileStatsText(value)) return value
        }
        // No meta/description fallback: Instagram's share sentence is never a bio.
        return ""
    }

    private fun extractOgProfileBio(raw: String): String {
        val text = normalizeProfileText(raw).trim()
        if (text.isBlank()) return ""
        var body = text
        // "13K Followers, 836 Following, 3 Posts - <the rest>"
        val parts = text.split(Regex("\\s+[-–—]\\s+"), limit = 2)
        if (parts.size == 2) {
            val head = profileCounts(parts[0])
            if (!head.isNull("followers") || !head.isNull("following") || !head.isNull("posts")) {
                body = parts[1].trim()
            }
        }
        val quoted = Regex("""on Instagram:\s*["“](.*)["”]\s*$""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(body)?.groupValues?.get(1)?.trim()?.trim('\u200e', '\u200f').orEmpty()
        if (quoted.isNotBlank()) {
            return if (isGenericBio(quoted) || isProfileStatsText(quoted)) "" else quoted
        }
        if (isGenericBio(body) || isProfileStatsText(body)) return ""
        if (Regex(""".+\(@?[\w.]+\)\s*(?:on|على)\s+Instagram$""", RegexOption.IGNORE_CASE).matches(body)) return ""
        return body
    }

    private fun mergeProfileUser(user: JSONObject, extra: JSONObject) {
        if (extractUserBio(user).isBlank()) {
            val bio = extractUserBio(extra)
            if (bio.isNotBlank()) user.put("biography", bio)
        }
        for (key in listOf("full_name", "username", "profile_pic_url_hd", "profile_pic_url", "id", "pk")) {
            if (user.optString(key).isBlank() && extra.optString(key).isNotBlank()) user.put(key, extra.optString(key))
        }
        for (key in listOf("follower_count", "following_count", "media_count", "external_url")) {
            if (user.isNull(key) && !extra.isNull(key)) user.put(key, extra.opt(key))
        }
        extra.optJSONArray("bio_links")?.let { user.put("bio_links", it) }
    }

    private fun extractUserBio(user: JSONObject): String {
        val value = user.opt("biography")
        val biography = when (value) {
            is String -> normalizeProfileText(value)
            is JSONObject -> normalizeProfileText(value.optString("text").ifBlank { value.optString("raw_text") })
            else -> ""
        }
        if (biography.isNotBlank() && !isProfileStatsText(biography)) return biography
        val entities = user.optJSONObject("biography_with_entities")
        val entityBio = normalizeProfileText(entities?.optString("raw_text").orEmpty())
        return entityBio.takeUnless { isProfileStatsText(it) }.orEmpty()
    }

    /** Counts from a profile description: number before the label or after it. */
    private fun profileCounts(description: String): JSONObject {
        val flat = ARABIC_MARKS_RE.replace(description, "")
        val out = JSONObject()
        for ((kind, labels) in COUNT_LABELS) {
            var value: Long? = null
            val before = Regex("(?<![0-9٠-٩])($COUNT_NUM)\\s*(?:من\\s+)?(?:$labels)", RegexOption.IGNORE_CASE)
                .find(flat)
            if (before != null) {
                value = parseCompactNumber(before.groupValues[1])
            } else {
                val after = Regex("(?:$labels)\\s*[:：]?\\s*($COUNT_NUM)", RegexOption.IGNORE_CASE).find(flat)
                if (after != null) value = parseCompactNumber(after.groupValues[1])
            }
            out.put(kind, value ?: JSONObject.NULL)
        }
        return out
    }

    private fun isProfileStatsText(text: String): Boolean {
        val counts = profileCounts(text)
        val found = COUNT_LABELS.count { !counts.isNull(it.first) }
        if (found >= 2) return true
        val residue = PROFILE_STAT_RE.replace(text, "").trim(' ', ',', '،', '·', '|', '-', '–')
        return found == 1 && residue.isBlank()
    }

    private fun isGenericBio(text: String): Boolean {
        val value = text.trim()
        if (value.isEmpty()) return true
        if (GENERIC_BIO_RE.containsMatchIn(value)) return true
        return value.lowercase(Locale.US).contains("create an account or log in to instagram")
    }

    private fun parseCompactNumber(raw: String): Long? {
        val western = raw.map { char ->
            when (char) {
                in '٠'..'٩' -> ('0'.code + (char.code - '٠'.code)).toChar()
                else -> char
            }
        }.joinToString("")
        val clean = western.replace(",", "").replace("٬", "").replace("٫", ".")
            .replace(" ", "").uppercase(Locale.US)
        val match = Regex("""^([\d.]+)([KMB]|ألف|مليون|مليار)?$""").find(clean) ?: return null
        val n = match.groupValues[1].toDoubleOrNull() ?: return null
        val mul = when (match.groupValues[2]) {
            "K", "ألف", "آلاف" -> 1e3
            "M", "مليون" -> 1e6
            "B", "مليار" -> 1e9
            else -> 1.0
        }
        return (n * mul).toLong()
    }

    private fun unescapeJson(value: String): String {
        val out = value.replace("\\n", "\n").replace("\\/", "/").replace("\\\"", "\"").replace("\\u0026", "&")
        return decodeEntities(Regex("""\\u([0-9a-fA-F]{4})""").replace(out) {
            it.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: it.value
        }).trim()
    }

    private fun normalizeProfileText(raw: String): String {
        val decoded = decodeEntities(unescapeJson(raw))
        return Regex("\\S+").replace(decoded) { match ->
            val token = match.value
            if (token.any { it in "ÃÂðâØÙŸ" }) repairMojibakeToken(token) ?: token else token
        }.trim()
    }

    private fun repairMojibakeToken(token: String): String? {
        val bytes = runCatching {
            val encoded = java.nio.charset.Charset.forName("windows-1252").newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(token))
            ByteArray(encoded.remaining()).also { encoded.get(it) }
        }.getOrNull() ?: return null
        val repaired = runCatching {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrNull() ?: return null
        return repaired.takeIf { it != token && '\uFFFD' !in it }
    }

    private fun decodeEntities(value: String): String {
        val basic = value.replace("&amp;", "&").replace("&quot;", "\"").replace("&#039;", "'")
            .replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&nbsp;", " ").replace("&bull;", "•").replace("&mdash;", "—")
            .replace("&ndash;", "–").replace("&rsquo;", "’").replace("&lsquo;", "‘")
            .replace("&rdquo;", "”").replace("&ldquo;", "“")
        return Regex("&#(?:x([0-9a-fA-F]{1,6})|([0-9]{1,7}));?", RegexOption.IGNORE_CASE).replace(basic) { match ->
            val codePoint = match.groupValues[1].takeIf { it.isNotBlank() }?.toIntOrNull(16)
                ?: match.groupValues[2].toIntOrNull()
            if (codePoint != null && Character.isValidCodePoint(codePoint) && codePoint !in 0xD800..0xDFFF) {
                String(Character.toChars(codePoint))
            } else {
                match.value
            }
        }
    }

    private fun hostOk(url: String): Boolean {
        return try {
            val parsed = url.toHttpUrlOrNull() ?: return false
            if (parsed.scheme != "https") return false
            val host = parsed.host.lowercase(Locale.US)
            if (host.isEmpty() || host[0].isDigit() || ":" in host) return false
            ALLOWED.any { host == it || host.endsWith(".$it") }
        } catch (_: Exception) {
            false
        }
    }

    private fun signUrl(url: String): String {
        val exp = System.currentTimeMillis() / 1000 + TOKEN_TTL
        val sig = hmac("$exp.$url")
        val blob = JSONObject().put("e", exp).put("u", url).put("s", sig).toString()
            .toByteArray(StandardCharsets.UTF_8)
        return URLEncoder.encode(blob.toHex(), "UTF-8")
    }

    private fun unsignUrl(token: String): String {
        val data = try {
            JSONObject(String(token.hexToBytes(), StandardCharsets.UTF_8))
        } catch (_: Exception) {
            throw ApiException(400, "token")
        }
        val url = data.optString("u")
        val exp = data.optLong("e")
        val sig = data.optString("s")
        if (exp < System.currentTimeMillis() / 1000) throw ApiException(410, "expired")
        if (!MessageDigest.isEqual(hmac("$exp.$url").toByteArray(), sig.toByteArray())) throw ApiException(400, "token")
        if (!hostOk(url)) throw ApiException(400, "host")
        return url
    }

    private fun hmac(value: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(value.toByteArray(StandardCharsets.UTF_8)).toHex()
    }

    private fun safeFilePart(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._-]"), "_").take(36).ifBlank { "nada" }

    class SaveBatch(val username: String, val kind: String, val files: List<SaveFile>)
    class SaveFile(val url: String, val name: String, val mime: String)
    class MediaStream(val response: okhttp3.Response, val contentType: String, val remoteUrl: String) {
        val body get() = response.body
        fun close() = response.close()
    }
    class ApiException(val status: Int, val code: String) : Exception(code)

    companion object {
        private const val UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_6 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.6 Mobile/15E148 Safari/604.1"
        private const val APP_ID = "936619743392459"
        private const val IG_ANDROID_APP_ID = "567067343352427"
        private const val IG_MOBILE_UA =
            "Instagram 192.168.2.5.74 Android (31/12; 420dpi; 1080x2130; Xiaomi; M2101K6G; alioth; qcom; en_US; 376229147)"

        // The desktop page embeds the profile object (biography, bio links, counts,
        // verified, private, preloaded posts); the mobile page usually has meta tags only.
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        // Count labels as Instagram writes them. Arabic uses "متابع" for followers and
        // "متابعة" for following, with the number before or after the label.
        private const val COUNT_NUM = "[0-9٠-٩][0-9٠-٩.,٬٫]*(?:\\s*(?:[KMB]|ألف|آلاف|مليون|مليار))?"
        private val COUNT_LABELS = listOf(
            "followers" to "(?:followers?|متابع(?:ون|ين|ات)?|المتابع(?:ون|ين|ات)?|abonnés?|seguidores)",
            "following" to "(?:following|يتابع(?:ون)?|أتابع|متابعة|abonnements?|seguidos)",
            "posts" to "(?:posts?|منشور(?:ات)?|المنشور(?:ات)?|publications?|publicaciones)",
        )
        private val PROFILE_STAT_RE = Regex(
            "($COUNT_NUM)\\s*(?:من\\s+)?(?:${COUNT_LABELS.joinToString("|") { it.second }})",
            RegexOption.IGNORE_CASE,
        )
        private val GENERIC_BIO_RE = Regex(
            "^(?:See Instagram photos and videos|Create an account or log in" +
                "|يمكنك مشاهدة الصور ومقاطع الفيديو|شاهد الصور ومقاطع الفيديو" +
                "|Regardez des photos et vidéos|Voir les photos et vidéos|Mira fotos y videos)",
            RegexOption.IGNORE_CASE,
        )
        private val ARABIC_MARKS_RE = Regex("[\\u064b-\\u0652\\u0670\\u200e\\u200f\\u202a-\\u202e]")
        private const val TOKEN_TTL = 45 * 60L

        // Ten username lookups per minute, one every six seconds.
        private const val PROFILE_MIN_GAP_MS = 6_000L
        private const val PROFILE_RETRY_BACKOFF_MS = 5_000L
        private val SHORT_RE = Regex("^[A-Za-z0-9_-]{5,32}$")
        private val USER_RE = Regex("^[A-Za-z0-9._]{1,30}$")
        private val USER_PAGE_RE = Regex(
            "(?:https?://)?(?:www\\.)?(?:instagram\\.com|instagr\\.am)/([A-Za-z0-9._]+)/?",
            RegexOption.IGNORE_CASE,
        )
        private val RESERVED = setOf("p", "reel", "reels", "tv", "stories", "explore", "accounts", "about", "legal", "privacy", "terms", "lite", "share", "s")
        private const val MAX_CDN_ATTEMPTS = 2
        private const val MAX_POST_HTML_BYTES = 4 * 1024 * 1024
        private val ALLOWED = listOf("cdninstagram.com", "fbcdn.net", "cdninstagram.net", "fbsbx.com")
    }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

private fun String.hexToBytes(): ByteArray {
    val clean = URLDecoder.decode(this, "UTF-8")
    require(clean.length % 2 == 0)
    return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
