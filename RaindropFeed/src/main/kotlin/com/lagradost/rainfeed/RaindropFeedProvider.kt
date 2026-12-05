package com.lagradost.rainfeed

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * v2: nothing is looked up on X from the phone for tiles. The sync job (tools/xsync) stores
 * everything the plugin needs inside each Raindrop bookmark:
 *   cover   -> thumbnail (tile poster)
 *   note    -> direct video URL(s), one per line
 *   excerpt -> tweet text
 *   tags    -> account name + "xsync" (+ "priority" for priority accounts)
 * so tiles and playback are a single Raindrop request each.
 *
 * Backup: if a bookmark has no stored video link, loadLinks asks vxtwitter, then FxTwitter,
 * for that one tweet. One request per tap, so no rate-limit problem.
 *
 * Home page: "Priority Latest", "Latest" (everything that is not priority), "Random Videos",
 * "Random Imported", 5 random priority accounts, 5 random other accounts and 10 random imported
 * accounts (imported = an account tag that is not in accounts.json). The random picks stay the
 * same for 6 hours, then change. Each random shelf leaves out the account shelves of its own kind.
 * "Random Videos" only uses accounts.json accounts and "Random Imported" only the others, so the
 * two never share a video.
 */
class RaindropFeedProvider : MainAPI() {
    override var mainUrl = "https://api.raindrop.io"
    override var name = "Raindrop Feed"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Others)

    private val pageSize = 16
    private val maxPages = 6
    private val syncTag = "xsync"
    private val priorityTag = "priority"

    private val priorityShelfCount = 5
    private val otherShelfCount = 5
    private val importedShelfCount = 10
    private val importedMinVideos = 10 // smaller accounts get no shelf of their own
    private val searchPageSize = 50
    private val rotationMs = 6L * 60L * 60L * 1000L

    private val randomApiPageSize = 50 // Raindrop's maximum per request

    private val token: String
        get() = CloudStreamApp.context
            ?.let { feedPrefs(it).getString(FEED_TOKEN_KEY, "") }
            ?: ""

    private fun authHeaders() = mapOf("Authorization" to "Bearer $token")

    data class FeedItem(
        @JsonProperty("_id") val id: Long,
        val title: String?,
        val excerpt: String?,
        val note: String?,
        val link: String,
        val cover: String?,
        val tags: List<String>?
    )

    data class FeedResponse(val items: List<FeedItem>, val count: Int)

    data class TagCount(@JsonProperty("_id") val id: String, val count: Int)
    data class FiltersResponse(val tags: List<TagCount>?)

    // Backup lookup shapes (vxtwitter and FxTwitter). Unknown fields are ignored.
    data class VxMedia(val type: String?, val url: String?)
    data class VxTweet(@JsonProperty("media_extended") val mediaExtended: List<VxMedia>?)
    data class FxVideo(val url: String?)
    data class FxMedia(val videos: List<FxVideo>?)
    data class FxTweetBody(val media: FxMedia?)
    data class FxResponse(val tweet: FxTweetBody?)

    private val tweetIdRegex = Regex("status/(\\d+)")
    private val tweetRegex =
        Regex("(?:x|twitter|vxtwitter|fxtwitter|fixupx|fixvx)\\.com/([^/?#]+)/status/(\\d+)")

    private val backupHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    )

    // Raindrop search: "#tag" filters by tag, a bare word searches text.
    private suspend fun fetch(search: String, page: Int, perPage: Int): List<FeedItem> {
        val q = URLEncoder.encode(search, "UTF-8")
        return app.get(
            "$mainUrl/rest/v1/raindrops/0?sort=-created&perpage=$perPage&page=$page&search=$q",
            headers = authHeaders()
        ).parsedSafe<FeedResponse>()?.items ?: emptyList()
    }

    private fun FeedItem.toTile(): SearchResponse =
        newMovieSearchResponse(
            title?.takeIf { it.isNotBlank() } ?: link,
            link,
            TvType.Movie
        ) {
            this.posterUrl = cover?.takeIf { it.isNotBlank() }
        }
    // ---------- Account lists (downloaded from accounts.json in the repo) ----------

    private val configTtlMs = 60L * 60L * 1000L

    private suspend fun refreshAccountsIfStale() {
        val ctx = CloudStreamApp.context ?: return
        val prefs = feedPrefs(ctx)
        val age = System.currentTimeMillis() - prefs.getLong(FEED_CONFIG_TS_KEY, 0L)
        if (age < configTtlMs && feedPriority(ctx).isNotEmpty()) return
        try {
            val res = app.get(ACCOUNTS_URL, timeout = 10L)
            if (res.code != 200) return
            val obj = JSONObject(res.text)
            if (obj.optJSONArray("priority") == null && obj.optJSONArray("accounts") == null) return
            prefs.edit()
                .putString(FEED_CONFIG_KEY, res.text)
                .putLong(FEED_CONFIG_TS_KEY, System.currentTimeMillis())
                .apply()
        } catch (e: Exception) {
            // keep the last downloaded copy
        }
    }

    // ---------- Imported accounts (tag counts from Raindrop) ----------

    private val refreshMutex = Mutex()
    private var lastTagAttempt = 0L

    private suspend fun refreshTagsIfStale() {
        val ctx = CloudStreamApp.context ?: return
        if (token.isBlank()) return
        val prefs = feedPrefs(ctx)
        val now = System.currentTimeMillis()
        val saved = prefs.getLong(FEED_TAGS_TS_KEY, 0L)
        if (now - saved < configTtlMs) return
        // After a failure, don't let every shelf try again at once.
        if (now - lastTagAttempt < 60_000L) return
        lastTagAttempt = now
        try {
            val q = URLEncoder.encode("#$syncTag", "UTF-8")
            val tags = app.get(
                "$mainUrl/rest/v1/filters/0?tagsSort=-count&search=$q",
                headers = authHeaders(),
                timeout = 15L
            ).parsedSafe<FiltersResponse>()?.tags ?: return
            if (tags.isEmpty()) return
            val obj = JSONObject()
            tags.filter { it.id.isNotBlank() }.forEach { obj.put(it.id, it.count) }
            prefs.edit()
                .putString(FEED_TAGS_KEY, obj.toString())
                .putLong(FEED_TAGS_TS_KEY, now)
                .apply()
        } catch (e: Exception) {
            // keep the last downloaded copy
        }
    }

    private suspend fun refreshLists() = refreshMutex.withLock {
        refreshAccountsIfStale()
        refreshTagsIfStale()
    }

    /** Called at app start so the account shelves exist when the home page opens. */
    fun warmUp() {
        CoroutineScope(Dispatchers.IO).launch { refreshLists() }
    }
    // ---------- Main page ----------

    // The number of the current 6-hour window (local time).
    private fun currentBucket(): Long {
        val now = System.currentTimeMillis()
        return (now + java.util.TimeZone.getDefault().getOffset(now)) / rotationMs
    }

    // Same picks for the whole 6-hour window, a new random set after that.
    private fun pick(list: List<String>, count: Int, salt: Long, bucket: Long): List<String> {
        if (list.size <= count) return list
        return list.shuffled(kotlin.random.Random(bucket + salt)).take(count)
    }

    // Each account gets its own random rank per window, so a new import does not
    // reshuffle all the shelves that are already showing.
    private fun pickImported(list: List<Pair<String, Int>>, bucket: Long): List<String> =
        list.filter { it.second >= importedMinVideos }
            .map { it.first }
            .sortedBy { kotlin.random.Random((bucket shl 32) + it.lowercase().hashCode()).nextLong() }
            .take(importedShelfCount)

    override val mainPage: List<MainPageData>
        get() {
            val shelves = mutableListOf(
                "priority" to "Priority Latest",
                "all" to "Latest"
            )
            val ctx = CloudStreamApp.context
            if (ctx != null) {
                val bucket = currentBucket()
                val picked = pick(feedPriority(ctx), priorityShelfCount, 1L, bucket) +
                        pick(feedAccounts(ctx), otherShelfCount, 2L, bucket)
                // The random shelf carries the window and the accounts shown with it,
                // so it always matches the account shelves.
                shelves.add("random:$bucket:${picked.joinToString(",")}" to "Random Videos")
                val imported = feedImported(ctx)
                val pickedImported = pickImported(imported, bucket)
                if (imported.isNotEmpty()) {
                    shelves.add(
                        "imported:$bucket:${pickedImported.joinToString(",")}" to "Random Imported"
                    )
                }
                (picked + pickedImported).forEach { shelves.add("acct:$it" to it) }
            }
            return mainPageOf(*shelves.toTypedArray())
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page == 1) refreshLists()
        val data = request.data
        if (data.startsWith("random:")) return randomShelf(page, request, randomVideos)
        if (data.startsWith("imported:")) return randomShelf(page, request, randomImported)
        val search = when {
            data == "priority" -> "#$syncTag #$priorityTag"
            // "#xsync" too, so older hand-saved bookmarks that share the account tag stay out.
            data.startsWith("acct:") -> "#$syncTag #${data.removePrefix("acct:")}"
            // "Latest" leaves out priority videos, so the two shelves never share a video.
            else -> "#$syncTag -#$priorityTag"
        }
        val items = fetch(search, page - 1, pageSize)
        return newHomePageResponse(
            request.name,
            items.map { it.toTile() },
            page < maxPages && items.size >= pageSize
        )
    }

    // ---------- Random Videos ----------

    // One shuffled set per 6-hour window. Every page is a slice of it, so scrolling never
    // repeats a video. A complete set is saved, so it survives an app restart.
    private class RandomState(val prefKey: String) {
        var key = ""
        var items: List<FeedItem> = emptyList()
        var complete = false
        val mutex = Mutex()
    }

    private val randomVideos = RandomState("${FEED_RANDOM_KEY}_listed")
    private val randomImported = RandomState(FEED_IMPORTED_KEY)

    private suspend fun randomShelf(
        page: Int,
        request: MainPageRequest,
        state: RandomState
    ): HomePageResponse {
        val items = state.mutex.withLock { randomSet(request.data, page, state) }
        val slice = items.drop((page - 1) * pageSize).take(pageSize)
        return newHomePageResponse(
            request.name,
            slice.map { it.toTile() },
            page < maxPages && items.size > page * pageSize
        )
    }

    private suspend fun randomSet(key: String, page: Int, state: RandomState): List<FeedItem> {
        // Reuse the set in memory; an incomplete one is retried when the shelf reloads.
        if (key == state.key && (state.complete || (page > 1 && state.items.isNotEmpty()))) {
            return state.items
        }
        val saved = loadRandomSet(key, state.prefKey)
        val (items, complete) = when {
            saved.isNotEmpty() -> saved to true
            state === randomImported -> buildAccountSet(key, importedAccounts(), false)
            else -> buildAccountSet(key, listedAccounts(), true)
        }
        if (complete && saved.isEmpty() && items.isNotEmpty()) {
            saveRandomSet(key, items, state.prefKey)
        }
        state.key = key
        state.items = items
        state.complete = complete && items.isNotEmpty()
        return items
    }

    // null means the request failed.
    private suspend fun fetchOrNull(search: String, page: Int, perPage: Int): FeedResponse? =
        try {
            val q = URLEncoder.encode(search, "UTF-8")
            app.get(
                "$mainUrl/rest/v1/raindrops/0?sort=-created&perpage=$perPage&page=$page&search=$q",
                headers = authHeaders()
            ).parsedSafe<FeedResponse>()
        } catch (e: Exception) {
            null
        }

    private fun importedAccounts(): List<Pair<String, Int>> =
        CloudStreamApp.context?.let { feedImported(it) }.orEmpty()

    // The accounts.json accounts that have videos, with their counts.
    private fun listedAccounts(): List<Pair<String, Int>> {
        val ctx = CloudStreamApp.context ?: return emptyList()
        val raw = feedPrefs(ctx).getString(FEED_TAGS_KEY, null) ?: return emptyList()
        val listed = (feedPriority(ctx) + feedAccounts(ctx)).map { it.lowercase() }.toSet()
        return try {
            val obj = JSONObject(raw)
            val out = mutableListOf<Pair<String, Int>>()
            val names = obj.keys()
            while (names.hasNext()) {
                val name = names.next()
                if (name.lowercase() in listed) out.add(name to obj.optInt(name))
            }
            out.sortedBy { it.first.lowercase() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // Both random shelves: picks accounts from its own group (bigger ones more often) and takes
    // a random handful from each. key = "<shelf>:<window>:<accounts on screen>"
    private suspend fun buildAccountSet(
        key: String,
        accounts: List<Pair<String, Int>>,
        skipNewest: Boolean
    ): Pair<List<FeedItem>, Boolean> {
        val parts = key.split(":", limit = 3)
        val bucket = parts.getOrNull(1)?.toLongOrNull() ?: currentBucket()
        val shown = parts.getOrNull(2).orEmpty().split(",").map { it.lowercase() }.toSet()

        val all = accounts.filter { it.second > 0 }
        // If every account of the group is already on screen, use them anyway.
        val pool = all.filter { it.first.lowercase() !in shown }.ifEmpty { all }
        if (pool.isEmpty()) return emptyList<FeedItem>() to false

        val random = kotlin.random.Random(bucket)
        // Weighted random order: more videos, more likely to come first.
        val order = pool
            .map { it to Math.log(1.0 - random.nextDouble()) / it.second }
            .sortedByDescending { it.second }
            .map { it.first }

        val wanted = pageSize * maxPages
        val spread = minOf(12, pool.size)
        val perAccount = minOf((wanted + spread - 1) / spread, randomApiPageSize)

        var failures = 0
        var requests = 0
        val found = LinkedHashMap<Long, FeedItem>()
        // A second round fills the gap when there are few accounts or short pages.
        for ((account, count) in order + order) {
            // At most 20 requests; stop early if Raindrop keeps refusing.
            if (found.size >= wanted || requests >= 20 || failures >= 3) break
            requests++
            val pages = (count - 1) / perAccount + 1
            // Random Videos skips each account's newest handful (the Latest shelves show those).
            val first = if (skipNewest && pages > 2) 1 else 0
            val res = fetchOrNull(
                "#$syncTag #$account", first + random.nextInt(pages - first), perAccount
            )
            if (res == null) failures++ else res.items.forEach { found[it.id] = it }
        }
        val items = found.values.toList().shuffled(random).take(wanted)
        return items to (failures == 0)
    }

    private fun loadRandomSet(key: String, prefKey: String): List<FeedItem> {
        val ctx = CloudStreamApp.context ?: return emptyList()
        val raw = feedPrefs(ctx).getString(prefKey, null) ?: return emptyList()
        return try {
            val obj = JSONObject(raw)
            if (obj.optString("key") != key) return emptyList()
            val arr = obj.getJSONArray("items")
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                FeedItem(
                    o.getLong("id"), o.optString("title"), null, null,
                    o.getString("link"), o.optString("cover"), null
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // Only what a tile needs. A new window overwrites the old set.
    private fun saveRandomSet(key: String, items: List<FeedItem>, prefKey: String) {
        val ctx = CloudStreamApp.context ?: return
        val arr = JSONArray()
        items.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("title", it.title ?: "")
                    .put("link", it.link)
                    .put("cover", it.cover ?: "")
            )
        }
        val json = JSONObject().put("key", key).put("items", arr).toString()
        feedPrefs(ctx).edit().putString(prefKey, json).apply()
    }

    // Typing an account name (with or without @) lists that account's videos;
    // anything else is a text search over the synced videos. 50 results per page.
    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val q = query.trim().removePrefix("@")
        val ctx = CloudStreamApp.context
        val isAccount = ctx != null &&
            (feedPriority(ctx) + feedAccounts(ctx) + feedImported(ctx).map { it.first })
                .any { it.equals(q, ignoreCase = true) }
        val search = if (isAccount) "#$syncTag #$q" else "$q #$syncTag"
        // CloudStream counts pages from 1, Raindrop from 0.
        val items = fetch(search, page - 1, searchPageSize)
        return newSearchResponseList(items.map { it.toTile() }, items.size >= searchPageSize)
    }

    // ---------- Details + playback ----------

    private suspend fun findItem(url: String): FeedItem? {
        val id = tweetIdRegex.find(url)?.groupValues?.get(1)
        if (id != null) {
            val hit = fetch(id, 0, 5).firstOrNull { it.link.contains(id) }
            if (hit != null) return hit
        }
        return fetch(url, 0, 1).firstOrNull()
    }

    override suspend fun load(url: String): LoadResponse {
        val item = findItem(url) ?: throw ErrorLoadingException("Bookmark not found in Raindrop")
        return newMovieLoadResponse(
            item.title?.takeIf { it.isNotBlank() } ?: item.link,
            url,
            TvType.Movie,
            url
        ) {
            this.posterUrl = item.cover?.takeIf { it.isNotBlank() }
            this.plot = item.excerpt
            this.tags = item.tags?.filter { it != syncTag && it != priorityTag }
        }
    }

    // Backup: ask vxtwitter, then FxTwitter, for this one tweet's video link(s).
    private suspend fun backupVideoUrls(tweetUrl: String): List<String> {
        val m = tweetRegex.find(tweetUrl) ?: return emptyList()
        val (username, tweetId) = m.destructured

        try {
            val vx = app.get(
                "https://api.vxtwitter.com/$username/status/$tweetId",
                headers = backupHeaders,
                timeout = 8L
            ).parsedSafe<VxTweet>()
            val urls = vx?.mediaExtended
                ?.filter { it.type == "video" || it.type == "gif" }
                ?.mapNotNull { it.url?.takeIf { u -> u.startsWith("http") } }
                .orEmpty()
            if (urls.isNotEmpty()) return urls
        } catch (e: Exception) {
            // fall through to FxTwitter
        }

        try {
            val fx = app.get(
                "https://api.fxtwitter.com/$username/status/$tweetId",
                headers = backupHeaders,
                timeout = 8L
            ).parsedSafe<FxResponse>()
            val urls = fx?.tweet?.media?.videos
                ?.mapNotNull { it.url?.takeIf { u -> u.startsWith("http") } }
                .orEmpty()
            if (urls.isNotEmpty()) return urls
        } catch (e: Exception) {
            // nothing left to try
        }
        return emptyList()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val stored = findItem(data)?.note
            ?.lines()
            ?.map { it.trim() }
            ?.filter { it.startsWith("http") }
            .orEmpty()

        // Use the stored links; only if there are none, ask vxtwitter / FxTwitter.
        val urls = stored.ifEmpty { backupVideoUrls(data) }
        if (urls.isEmpty()) return false

        urls.forEachIndexed { i, videoUrl ->
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = if (urls.size > 1) "${this.name} ${i + 1}" else this.name,
                    url = videoUrl
                ) {
                    this.referer = "https://x.com/"
                    this.quality = Qualities.Unknown.value
                    this.type = ExtractorLinkType.VIDEO
                }
            )
        }
        return true
    }
}
