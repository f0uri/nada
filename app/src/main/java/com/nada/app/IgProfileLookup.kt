package com.nada.app

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Instagram profile lookup with no account and no keys.
 *
 * Primary: the public profile page read as the Googlebot crawler. The record
 * sits in the page's <script type="application/json" data-sjs> blocks under
 * xig_user_by_igid_v2, and up to twelve posts under polaris_timeline_connection.
 * Fallback: the profile embed read as facebookexternalhit; its data is an
 * escaped JSON string in "contextJSON" (no bio, no following count), and a
 * "contextJSON":null answer is the reliable not-found signal.
 *
 * Meta moves these things, so every URL, user agent, JSON key and pacing
 * number lives in [IgProfileConfig] and nowhere else.
 */
object IgProfileConfig {
    const val PROFILE_URL = "https://www.instagram.com/%s/"
    const val EMBED_URL = "https://www.instagram.com/%s/embed/"

    // The crawler gate is the exact string, not the word: a bare "Googlebot/2.1"
    // is answered with the login wall.
    const val UA_PROFILE = "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"
    const val UA_EMBED = "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"

    const val SJS_ATTR = "data-sjs"
    const val KEY_PROFILE = "xig_user_by_igid_v2"
    const val KEY_TIMELINE = "polaris_timeline_connection"
    const val KEY_CONTEXT_JSON = "contextJSON"

    const val MIN_GAP_MS = 3_000L
    const val COOLDOWN_BASE_MS = 10 * 60_000L
    const val COOLDOWN_MAX_MS = 60 * 60_000L
    const val MAX_POSTS = 12
    const val MAX_BODY_BYTES = 4 * 1024 * 1024

    const val PREFS = "nada-profile-lookup"
    const val PREF_UNTIL = "cooldown_until_ms"
    const val PREF_WALLS = "wall_count"

    // Control lookups: a route only earns the right to say "not found" when it
    // finds a certainly-taken account and misses a certainly-free one. It is
    // re-checked every CONTROL_TTL_LOOKUPS lookups.
    const val CONTROL_TAKEN = "instagram"
    const val CONTROL_FREE = "zzqxjvkwpfmbgtyrnhax"
    const val CONTROL_TTL_LOOKUPS = 100

    // Route health: after ROUTE_FAILURE_LIMIT misses a route rests, and is
    // re-probed once every ROUTE_PROBE_EVERY lookups instead of per handle.
    const val ROUTE_FAILURE_LIMIT = 3
    const val ROUTE_PROBE_EVERY = 100

    private val USERNAME_CHARS: Set<Char> =
        (('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('.', '_')).toSet()

    // Names Instagram keeps for its own routes; they can never be accounts.
    private val RESERVED = setOf(
        "p", "reel", "reels", "tv", "stories", "explore", "accounts", "about", "legal",
        "privacy", "terms", "lite", "share", "s", "admin", "api", "web", "help", "support",
        "press", "blog", "developer", "developers", "business", "direct", "challenge",
        "session", "login", "signup", "oauth", "graphql", "static", "cdn", "video",
        "photos", "tags", "locations", "topics", "invites", "download", "emails",
    )

    /** Local rules first: an impossible name never costs a request. */
    fun isValidUsername(value: String): Boolean {
        if (value.length !in 1..30) return false
        if (!value.all { it in USERNAME_CHARS }) return false
        if (value.startsWith('.') || value.endsWith('.') || value.contains("..")) return false
        return value.lowercase(Locale.US) !in RESERVED
    }
}

/**
 * The cooldown survives a restart, so reopening the app does not retry into a
 * wall: ten minutes for the first wall, doubling per wall with no success,
 * capped at one hour. A successful lookup clears both.
 */
class IgProfileState(context: Context?) {
    private val prefs = context?.applicationContext
        ?.getSharedPreferences(IgProfileConfig.PREFS, Context.MODE_PRIVATE)

    var cooldownUntilMs: Long
        get() = prefs?.getLong(IgProfileConfig.PREF_UNTIL, 0L) ?: 0L
        private set(value) {
            prefs?.edit()?.putLong(IgProfileConfig.PREF_UNTIL, value)?.apply()
        }

    var wallCount: Int
        get() = prefs?.getInt(IgProfileConfig.PREF_WALLS, 0) ?: 0
        private set(value) {
            prefs?.edit()?.putInt(IgProfileConfig.PREF_WALLS, value)?.apply()
        }

    fun noteWall(now: Long = System.currentTimeMillis()): Long {
        var ms = IgProfileConfig.COOLDOWN_BASE_MS
        repeat(wallCount.coerceIn(0, 6)) { ms *= 2 }
        ms = ms.coerceAtMost(IgProfileConfig.COOLDOWN_MAX_MS)
        wallCount = wallCount + 1
        cooldownUntilMs = now + ms
        return cooldownUntilMs
    }

    fun noteSuccess() {
        wallCount = 0
        cooldownUntilMs = 0L
    }
}

class IgProfileLookup(private val state: IgProfileState) {

    class Result(
        val user: JSONObject?,
        val state: String,
        val source: String = "",
        val nextAllowedAt: Long = 0L,
        val reason: String = "",
    )

    private enum class FetchKind { OK, WALL, NOT_FOUND, ERROR }

    private class Fetch(val kind: FetchKind, val body: String = "")

    private class Parsed(val user: JSONObject, val state: String)

    private class Route(val name: String) {
        var failures = 0
        var nextProbeAt = 0
        var controlCheckedAt = -1
        var controlPassed = false
    }

    private enum class Verdict { FOUND, MISSING, FAILED }

    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()

    fun lookup(username: String): Result {
        if (!IgProfileConfig.isValidUsername(username)) throw InstagramClient.ApiException(400, "user")
        gate.acquire()
        try {
            val blockedUntil = state.cooldownUntilMs
            if (blockedUntil > System.currentTimeMillis()) {
                return Result(null, STATE_RATE_LIMITED, nextAllowedAt = blockedUntil)
            }
            lookups += 1
            if (usable(pageRoute)) {
                val page = fetch(IgProfileConfig.PROFILE_URL.format(username), IgProfileConfig.UA_PROFILE)
                when (page.kind) {
                    FetchKind.WALL -> return walled()
                    FetchKind.NOT_FOUND -> {
                        pageRoute.failures = 0
                        // A miss only counts from a route that proved it can still
                        // tell a real account from a free name.
                        if (controlPasses(pageRoute)) return Result(null, STATE_NOT_FOUND, pageRoute.name)
                    }
                    FetchKind.OK -> {
                        val parsed = parsePage(page.body)
                        if (parsed != null) {
                            pageRoute.failures = 0
                            state.noteSuccess()
                            return Result(parsed.user, parsed.state, pageRoute.name)
                        }
                        // A 200 without the record is the shell page, not an answer.
                        pageRoute.failures += 1
                    }
                    FetchKind.ERROR -> pageRoute.failures += 1
                }
            }
            if (!usable(embedRoute)) {
                return Result(null, STATE_UNKNOWN, reason = REASON_ROUTE)
            }
            val embed = fetch(IgProfileConfig.EMBED_URL.format(username), IgProfileConfig.UA_EMBED)
            return when (embed.kind) {
                FetchKind.WALL -> walled()
                FetchKind.NOT_FOUND -> {
                    embedRoute.failures = 0
                    notFound(embedRoute)
                }
                FetchKind.ERROR -> {
                    embedRoute.failures += 1
                    Result(null, STATE_UNKNOWN, embedRoute.name, reason = REASON_ROUTE)
                }
                FetchKind.OK -> {
                    val parsed = parseEmbed(embed.body)
                    when {
                        parsed == null -> {
                            embedRoute.failures += 1
                            Result(null, STATE_UNKNOWN, embedRoute.name, reason = REASON_ROUTE)
                        }
                        parsed.state == STATE_NOT_FOUND -> {
                            embedRoute.failures = 0
                            notFound(embedRoute)
                        }
                        else -> {
                            embedRoute.failures = 0
                            state.noteSuccess()
                            Result(parsed.user, parsed.state, embedRoute.name)
                        }
                    }
                }
            }
        } finally {
            gate.release()
        }
    }

    /**
     * "Not found" is a verdict, not a guess: the route has to pass the control
     * lookups before its miss is reported. When it cannot, the answer is
     * unknown, which is never shown as "this account does not exist".
     */
    private fun notFound(route: Route): Result =
        if (controlPasses(route)) Result(null, STATE_NOT_FOUND, route.name)
        else Result(null, STATE_UNKNOWN, route.name, reason = REASON_CONTROL)

    private fun controlPasses(route: Route): Boolean {
        if (route.controlCheckedAt >= 0 &&
            lookups - route.controlCheckedAt < IgProfileConfig.CONTROL_TTL_LOOKUPS
        ) {
            return route.controlPassed
        }
        val taken = probe(route, IgProfileConfig.CONTROL_TAKEN)
        val free = probe(route, IgProfileConfig.CONTROL_FREE)
        route.controlCheckedAt = lookups
        route.controlPassed = taken == Verdict.FOUND && free == Verdict.MISSING
        return route.controlPassed
    }

    private fun probe(route: Route, username: String): Verdict {
        if (route === pageRoute) {
            val page = fetch(IgProfileConfig.PROFILE_URL.format(username), IgProfileConfig.UA_PROFILE)
            return when (page.kind) {
                FetchKind.OK -> if (parsePage(page.body) != null) Verdict.FOUND else Verdict.MISSING
                FetchKind.NOT_FOUND -> Verdict.MISSING
                else -> Verdict.FAILED
            }
        }
        val embed = fetch(IgProfileConfig.EMBED_URL.format(username), IgProfileConfig.UA_EMBED)
        return when (embed.kind) {
            FetchKind.OK -> {
                val parsed = parseEmbed(embed.body)
                when {
                    parsed == null -> Verdict.FAILED
                    parsed.state == STATE_NOT_FOUND -> Verdict.MISSING
                    else -> Verdict.FOUND
                }
            }
            FetchKind.NOT_FOUND -> Verdict.MISSING
            else -> Verdict.FAILED
        }
    }

    /** A route that keeps failing rests, and is re-probed on its own schedule. */
    private fun usable(route: Route): Boolean {
        if (route.failures < IgProfileConfig.ROUTE_FAILURE_LIMIT) return true
        if (lookups >= route.nextProbeAt) {
            route.nextProbeAt = lookups + IgProfileConfig.ROUTE_PROBE_EVERY
            return true
        }
        return false
    }

    private fun walled(): Result {
        val until = state.noteWall()
        return Result(null, STATE_RATE_LIMITED, nextAllowedAt = until)
    }

    /** One request in flight app-wide, at least MIN_GAP_MS apart. */
    private fun pace() {
        val gap = IgProfileConfig.MIN_GAP_MS - (System.currentTimeMillis() - lastRequestMs)
        if (lastRequestMs > 0L && gap > 0L) {
            try {
                Thread.sleep(gap)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        lastRequestMs = System.currentTimeMillis()
    }

    private fun fetch(url: String, agent: String): Fetch {
        pace()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", agent)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Accept-Language", "ar,en-US;q=0.8,en;q=0.6")
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                when {
                    // The brief's two wall codes: park the whole feature, do not
                    // spend the second request into the same wall.
                    response.code == 429 || response.code == 401 -> Fetch(FetchKind.WALL)
                    response.code == 404 -> Fetch(FetchKind.NOT_FOUND)
                    // A profile Instagram will not serve to this client comes back as
                    // a redirect to the login page. That is "not served", not a wall
                    // and not a miss: the embed gets the next word.
                    response.code in 300..399 -> Fetch(FetchKind.ERROR)
                    !response.isSuccessful -> Fetch(FetchKind.ERROR)
                    else -> {
                        val body = readBounded(response.body?.byteStream(), IgProfileConfig.MAX_BODY_BYTES)
                        if (body.isBlank()) Fetch(FetchKind.ERROR) else Fetch(FetchKind.OK, body)
                    }
                }
            }
        } catch (_: IOException) {
            Fetch(FetchKind.ERROR)
        }
    }

    private fun readBounded(input: InputStream?, maxBytes: Int): String {
        if (input == null) return ""
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (total < maxBytes) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            total += read
        }
        return String(output.toByteArray(), Charsets.UTF_8)
    }

    private fun parsePage(html: String): Parsed? {
        val record = findRecord(html, IgProfileConfig.KEY_PROFILE) ?: return null
        val user = unwrapUser(record)
        if (user.optString("username").isBlank()) return null
        val timeline = findRecord(html, IgProfileConfig.KEY_TIMELINE)
        user.put("_page_posts", postsFromTimeline(timeline))
        val private = user.opt("is_private") == true
        return Parsed(user, if (private) STATE_PRIVATE else STATE_OK)
    }

    private fun parseEmbed(html: String): Parsed? {
        val value = contextValue(html) ?: return null
        // The reliable not-found signal: the embed answers 200 with a null context.
        if (value == "null") return Parsed(JSONObject(), STATE_NOT_FOUND)
        // A quoted value is a JSON string holding JSON; wrapping it in an object
        // lets the parser do the unescaping instead of a hand-written table.
        val inner = runCatching { JSONObject("{\"v\":$value}").optString("v") }.getOrNull().orEmpty()
        if (inner.isBlank() || inner == "null") return Parsed(JSONObject(), STATE_NOT_FOUND)
        val root = runCatching { JSONObject(inner) }.getOrNull() ?: return null
        val context = root.optJSONObject("context") ?: root
        val username = context.optString("username")
        if (username.isBlank()) return Parsed(JSONObject(), STATE_NOT_FOUND)
        val owner = context.optJSONObject("owner")
        val user = JSONObject()
            .put("username", username)
            .put("full_name", context.optString("full_name"))
            .put("profile_pic_url", context.optString("profile_pic_url"))
            .put("follower_count", context.opt("followers_count") ?: JSONObject.NULL)
            .put("media_count", context.opt("posts_count") ?: JSONObject.NULL)
            .put("is_verified", context.opt("is_verified") ?: context.opt("verified") ?: JSONObject.NULL)
            .put("is_private", owner?.opt("is_private") ?: context.opt("is_private") ?: JSONObject.NULL)
            .put("id", context.optString("owner_id"))
            .put("pk", context.optString("owner_id"))
            .put("_page_posts", postsFromEmbed(context.optJSONArray("graphql_media")))
        val private = user.opt("is_private") == true
        return Parsed(user, if (private) STATE_PRIVATE else STATE_OK)
    }

    /**
     * The raw contextJSON value: a quoted string literal, or the token null.
     * Found by scanning, because a regex over a 200 KB single line blows the
     * stack instead of matching.
     */
    private fun contextValue(html: String): String? {
        val marker = "\"${IgProfileConfig.KEY_CONTEXT_JSON}\""
        var from = 0
        while (true) {
            val at = html.indexOf(marker, from)
            if (at < 0) return null
            var i = at + marker.length
            while (i < html.length && html[i].isWhitespace()) i++
            if (i < html.length && html[i] == ':') {
                i++
                while (i < html.length && html[i].isWhitespace()) i++
                if (i < html.length && html[i] == '"') {
                    val end = closingQuote(html, i)
                    if (end > i) return html.substring(i, end + 1)
                }
                if (html.startsWith("null", i)) return "null"
            }
            from = at + marker.length
        }
    }

    private fun closingQuote(text: String, start: Int): Int {
        var escaped = false
        var i = start + 1
        while (i < text.length) {
            val char = text[i]
            when {
                escaped -> escaped = false
                char == '\\' -> escaped = true
                char == '"' -> return i
            }
            i++
        }
        return -1
    }

    /** The record is sometimes wrapped: {..., "user": {...}} around the account. */
    private fun unwrapUser(record: JSONObject): JSONObject {
        if (record.optString("username").isNotBlank()) return record
        val nested = record.optJSONObject("user")
        if (nested != null && nested.optString("username").isNotBlank()) return nested
        return record
    }

    private fun findRecord(html: String, key: String): JSONObject? {
        for (block in sjsBlocks(html)) {
            val parsed: Any = runCatching { JSONObject(block) }.getOrNull()
                ?: runCatching { JSONArray(block) }.getOrNull()
                ?: continue
            val found = walk(parsed, key, 0)
            val record = when (found) {
                is JSONObject -> found
                is String -> runCatching { JSONObject(found) }.getOrNull()
                else -> null
            }
            if (record != null) return record
        }
        // A block that is not clean JSON still carries the record; read it by
        // balancing the braces after the key.
        return objectAfter(html, key)
    }

    private fun sjsBlocks(html: String): List<String> {
        val blocks = ArrayList<String>()
        var from = 0
        while (true) {
            val open = html.indexOf("<script", from)
            if (open < 0) break
            val close = html.indexOf("</script>", open)
            if (close < 0) break
            val headEnd = html.indexOf('>', open)
            if (headEnd in 0 until close) {
                val head = html.substring(open, headEnd)
                if (head.contains(IgProfileConfig.SJS_ATTR)) {
                    val body = html.substring(headEnd + 1, close).trim()
                    if (body.startsWith("{") || body.startsWith("[")) blocks.add(body)
                }
            }
            from = close + 9
        }
        return blocks
    }

    private fun walk(node: Any?, key: String, depth: Int): Any? {
        if (node == null || depth > 64) return null
        when (node) {
            is JSONObject -> {
                if (node.has(key)) {
                    val value = node.opt(key)
                    if (value != null && value != JSONObject.NULL) return value
                }
                val names = node.keys()
                while (names.hasNext()) {
                    val value = walk(node.opt(names.next()), key, depth + 1)
                    if (value != null) return value
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val value = walk(node.opt(i), key, depth + 1)
                    if (value != null) return value
                }
            }
        }
        return null
    }

    private fun objectAfter(html: String, key: String): JSONObject? {
        val marker = "\"$key\":"
        var from = 0
        while (true) {
            val at = html.indexOf(marker, from)
            if (at < 0) return null
            var start = at + marker.length
            while (start < html.length && html[start].isWhitespace()) start++
            if (start < html.length && html[start] == '{') {
                val end = matchBrace(html, start)
                if (end > start) {
                    val text = html.substring(start, end + 1)
                    runCatching { JSONObject(text) }.getOrNull()?.let { return it }
                }
            }
            from = at + marker.length
        }
    }

    private fun matchBrace(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        var i = start
        while (i < text.length) {
            val char = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }
            } else {
                when (char) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return -1
    }

    private fun postsFromTimeline(timeline: JSONObject?): JSONArray {
        val posts = JSONArray()
        if (timeline == null) return posts
        val edges = timeline.optJSONArray("edges")
        if (edges != null) {
            for (i in 0 until edges.length()) {
                val node = edges.optJSONObject(i)?.optJSONObject("node") ?: continue
                gridNode(node)?.let { posts.put(it) }
                if (posts.length() >= IgProfileConfig.MAX_POSTS) break
            }
            return posts
        }
        val items = timeline.optJSONArray("items") ?: return posts
        for (i in 0 until items.length()) {
            val node = items.optJSONObject(i) ?: continue
            gridNode(node)?.let { posts.put(it) }
            if (posts.length() >= IgProfileConfig.MAX_POSTS) break
        }
        return posts
    }

    private fun postsFromEmbed(items: JSONArray?): JSONArray {
        val posts = JSONArray()
        if (items == null) return posts
        for (i in 0 until items.length()) {
            val node = items.optJSONObject(i)?.optJSONObject("shortcode_media") ?: continue
            gridNode(node)?.let { posts.put(it) }
            if (posts.length() >= IgProfileConfig.MAX_POSTS) break
        }
        return posts
    }

    /** One grid node in the shape the app already packs: code, kind, preview. */
    private fun gridNode(node: JSONObject): JSONObject? {
        val shortcode = node.optString("code").ifBlank { node.optString("shortcode") }
        if (shortcode.isBlank()) return null
        val type = node.optInt("media_type", -1)
        val isVideo = node.opt("is_video") == true || type == 2 ||
            node.optString("__typename") == "GraphVideo"
        val preview = node.optString("display_url")
            .ifBlank { node.optString("thumbnail_src") }
            .ifBlank { node.optString("display_src") }
        return JSONObject()
            .put("code", shortcode)
            .put("is_video", isVideo)
            .put("media_type", if (type > 0) type else if (isVideo) 2 else 1)
            .put("product_type", node.optString("product_type"))
            .put("display_url", preview)
    }

    companion object {
        const val STATE_OK = "ok"
        const val STATE_PRIVATE = "private"
        const val STATE_NOT_FOUND = "not_found"
        const val STATE_RATE_LIMITED = "rate_limited"
        const val STATE_ERROR = "error"

        const val STATE_UNKNOWN = "unknown"
        const val REASON_CONTROL = "control"
        const val REASON_ROUTE = "route"

        // Process-wide, so the activity and the save service share one queue,
        // one set of route health counters and one control-check cache.
        private val gate = Semaphore(1, true)

        @Volatile
        private var lastRequestMs: Long = 0L

        private val pageRoute = Route("page")
        private val embedRoute = Route("embed")

        @Volatile
        private var lookups: Int = 0
    }
}
