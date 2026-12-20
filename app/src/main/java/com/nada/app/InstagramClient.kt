package com.nada.app

import android.content.Context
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
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Video media is resolved through ListnrService first; quicksave.my remains
 * the video fallback. For /p/ photo posts only, public post image metadata is
 * the final fallback after video/image resolvers fail. Profile metadata is a
 * separate feature and no media URL is extracted from profile/feed/story data.
 */
class InstagramClient(context: Context? = null) {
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

    // Username lookups live in IgProfileLookup: one request in flight app-wide,
    // three seconds apart, with a persisted cooldown when Instagram walls us.
    // Lazy, because the context handed in at construction has no base context yet.
    private val profileState by lazy { IgProfileState(context) }
    private val profileLookup by lazy { IgProfileLookup(profileState) }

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
    // IgProfileLookup owns the method, the pacing and the cooldown; this only
    // packs what it returns into the card's contract. A lookup that could not
    // read an account answers 200 with a state instead of an HTTP error, so the
    // card can say what happened: not_found, private, rate_limited or error.
    fun profile(raw: String): JSONObject {
        val username = parseUsername(raw)
        val result = profileLookup.lookup(username)
        val user = result.user
        if (user == null) {
            val out = JSONObject()
                .put("ok", true)
                .put("state", result.state)
                .put("username", username)
                .put("source", result.source)
            if (result.nextAllowedAt > 0L) out.put("next_allowed_at", result.nextAllowedAt)
            return out
        }
        user.put("full_name", normalizeProfileText(user.optString("full_name")))
        user.put("biography", extractUserBio(user))
        val profile = packProfile(user)
        profile.put("state", result.state)
        profile.put("source", result.source)
        profile.put("posts", packPosts(user.optJSONArray("_page_posts")))
        profile.put("cursor", "")
        return profile
    }

    /** Grid thumbnails are metadata; opening any item still calls Listnr. */
    private fun packPosts(nodes: JSONArray?): JSONArray {
        val out = JSONArray()
        if (nodes == null) return out
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            packGridItem(node)?.let { out.put(it) }
        }
        return out
    }

    /**
     * Paging past the preloaded posts needs a logged-in session, which this app
     * does not use. The card hides "more" because the lookup returns no cursor.
     */
    fun morePosts(userId: String, cursor: String): JSONObject =
        JSONObject().put("ok", true).put("posts", JSONArray()).put("cursor", "")

    /**
     * The Listnr contract covers reels/posts, not Instagram stories. Keep the
     * existing UI contract but never resolve story media from another server.
     */
    fun fetchStoriesOnce(userId: String, sessionCookie: String): JSONArray = JSONArray()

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
        private val ARABIC_MARKS_RE = Regex("[\\u064b-\\u0652\\u0670\\u200e\\u200f\\u202a-\\u202e]")
        private const val TOKEN_TTL = 45 * 60L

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
