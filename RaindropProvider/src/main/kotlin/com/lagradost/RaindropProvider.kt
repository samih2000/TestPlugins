package com.lagradost

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

// ---------- Video data saved inside the bookmark ----------
// "Save on play": the first time a video is played, its direct video link goes into the
// bookmark's Note and its thumbnail into the Cover. The sync job stores the same things.

// First Note line that is a real X video link (a t.co or other link does not count).
internal fun storedVideoUrl(note: String?): String? = note
    ?.lines()
    ?.map { it.trim() }
    ?.firstOrNull {
        it.startsWith("https://video.twimg.com/") || it.startsWith("http://video.twimg.com/")
    }

// Adds the video link on its own line. Anything already in the Note stays untouched.
internal fun noteWithVideo(note: String?, videoUrl: String): String {
    val existing = note?.trimEnd().orEmpty()
    return when {
        existing.isEmpty() -> videoUrl
        existing.contains(videoUrl) -> existing
        else -> existing + "\n" + videoUrl
    }
}

// X video thumbnails (not the "Not found" screenshots Raindrop makes of X's error pages).
internal fun isTwimgThumb(url: String?): Boolean =
    !url.isNullOrBlank() && url.startsWith("https://pbs.twimg.com/") && url.contains("_thumb/")

class RaindropProvider : MainAPI() {
    override var mainUrl = "https://api.raindrop.io"
    override var name = "Raindrop Videos"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Others)

    // ---------- Excluded bookmarks ----------

    // Bookmarks tagged "xsync" (automated sync and imported X videos) belong to the Raindrop Feed
    // plugin. Every list, search and tag count here leaves them out.
    private val excludedTag = "xsync"
    private val excludeSearch = "-#$excludedTag"

    // Raindrop "search" parameter: the given query (if any) plus the exclusion.
    private fun searchParam(query: String? = null): String {
        val full = if (query.isNullOrBlank()) excludeSearch else "$query $excludeSearch"
        return "&search=" + URLEncoder.encode(full, "UTF-8")
    }

    // ---------- Shelf layout ----------

    // Recent and Random keep their original sizes. CloudStream loads the next page when the
    // row is swiped to its end or the expanded grid is scrolled to the bottom.
    private val shelfRowSize = 16
    private val shelfMaxPages = 4 // Random Picks: 4 x 16 = 64 tiles
    private val recentMaxPages = 8 // 8 pages x 8 tiles = 64
    private val recentShelfSize = 8

    // Tag shelves: 10 shelves (+ Recently Added + Random Picks = 12 total, never more).
    // 12 tiles per page, up to 5 pages (60 tiles when expanded).
    private val tagShelfCount = 10
    private val tagPageSize = 12
    private val tagMaxPages = 5
    private val tagRotateCount = 3 // how many tag shelves are swapped out every rotation window
    private val tagMinCount = 5 // tags with fewer bookmarks make thin shelves, so they're skipped
    private val tagPoolMax = 100
    private val tagPoolTtlMs = 60L * 60L * 1000L
    private val tagRotationMs = 6L * 60L * 60L * 1000L

    private val tagPoolKey = "tag_pool_json_noxsync"
    private val tagPoolTsKey = "tag_pool_ts_noxsync"
    private val tagSelectionKey = "tag_selection_json"
    private val tagSelectionBucketKey = "tag_selection_bucket"

    // ---------- Tweet cache settings ----------

    // Resolved tweets (thumbnail, video URL, text) are stored on disk so a tile only needs the
    // network the first time it is ever shown.
    private val tweetCachePrefsName = "raindrop_tweet_cache"
    // Tweets with both a thumbnail and a video URL practically never change.
    private val tweetCacheFullTtlMs = 7L * 24L * 60L * 60L * 1000L
    // Incomplete results (no video, no thumbnail) are retried sooner, e.g. after adding X cookies.
    private val tweetCachePartialTtlMs = 60L * 60L * 1000L
    // Total failures (deleted tweet, rate limit) are only remembered for this session, briefly.
    private val tweetMissTtlMs = 10L * 60L * 1000L
    private val tweetCacheMaxEntries = 2500

    // Background pre-warm: how many tweet lookups it may run at once, and the pause between
    // them. Kept small so it can't starve lookups for tiles the user is actually looking at.
    private val prewarmWorkers = 2
    private val prewarmDelayMs = 200L

    // Each single request to vxtwitter / FxTwitter / X gives up after this many seconds, so a
    // hung connection can't hold one of the lookup slots for 30+ seconds.
    private val lookupTimeoutSec = 8L

    // A tile waits at most this long for its tweet lookup. A slow lookup keeps running in the
    // background and fills the cache, so the tile shows its thumbnail on the next load.
    private val tileFetchTimeoutMs = 10_000L

    // While diagnosing slow thumbnails: shows a short toast when a shelf has tiles without a
    // thumbnail, with the most recent failure reason. Set to false to silence it.
    private val debugToasts = false

    // Ignore unknown fields: vxtwitter returns many fields we don't declare.
    private val mapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private val raindropToken: String
        get() = com.lagradost.cloudstream3.CloudStreamApp.context
            ?.let { raindropPrefs(it).getString(RAINDROP_TOKEN_KEY, "") }
            ?: ""

    private fun authHeaders() = mapOf("Authorization" to "Bearer $raindropToken")

    // Home opens ~140 tiles at once, so these limits decide how fast thumbnails appear.
    // If vxtwitter starts answering HTTP 429, lower the permits or raise the delay.
    private val vxSemaphore = Semaphore(6)
    private val vxDelayMs = 100L

    private val twSemaphore = Semaphore(4)
    private val twDelayMs = 150L

    // In-memory layer in front of the disk cache: tweetId -> (time stored, tweet).
    private val tweetMemCache = ConcurrentHashMap<String, Pair<Long, VxTweet>>()
    // tweetId -> time of the last complete failure.
    private val tweetMissCache = ConcurrentHashMap<String, Long>()

    // Lookups run in their own scope so a tile that stops waiting doesn't cancel them.
    // Also means two tiles asking for the same tweet share one request.
    private val fetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<VxTweet?>>()

    // Every failure reason that gets recorded is also counted, for the debug toast.
    private val failureCounts = ConcurrentHashMap<String, AtomicInteger>()

    @Volatile
    private var lastFailure: String? = null
        set(value) {
            field = value
            if (value != null) failureCounts.getOrPut(value) { AtomicInteger() }.incrementAndGet()
        }

    private fun debugToast(message: String) {
        val ctx = com.lagradost.cloudstream3.CloudStreamApp.context ?: return
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
        }
    }

    data class RaindropItem(
        @JsonProperty("_id") val id: Long,
        val title: String?,
        val excerpt: String?,
        val link: String,
        val cover: String?,
        val type: String?,
        val tags: List<String>?,
        val note: String? = null
    )

    data class RaindropListResponse(
        val items: List<RaindropItem>,
        val count: Int
    )

    data class RaindropTag(
        @JsonProperty("_id") val id: String,
        val count: Int
    )

    // Shape of /filters: only the tag counts are needed.
    data class RaindropFiltersResponse(val tags: List<RaindropTag>?)

    data class VxMedia(val type: String?, val url: String?, val thumbnail_url: String?)
    data class VxTweet(
        val media_extended: List<VxMedia>?,
        val mediaURLs: List<String>?,
        val text: String? = null
    )

    // ---------- Link handling (inspired by Piko's "Clear tracking params" / "Handle custom links") ----------

    // Accepts x.com, twitter.com and the common embed-fixer domains.
    private val tweetRegex =
        Regex("(?:x|twitter|vxtwitter|fxtwitter|fixupx|fixvx)\\.com/([^/?#]+)/status/(\\d+)")

    private fun tweetIdOf(url: String): String? =
        tweetRegex.find(url)?.groupValues?.get(2)

    // https://vxtwitter.com/user/status/123?s=20&t=abc  ->  https://x.com/user/status/123
    private fun normalizeTweetUrl(url: String): String {
        val m = tweetRegex.find(url) ?: return url
        return "https://x.com/${m.groupValues[1]}/status/${m.groupValues[2]}"
    }

    // ---------- Tweet cache (memory + disk) ----------

    private fun tweetCachePrefs() =
        com.lagradost.cloudstream3.CloudStreamApp.context
            ?.getSharedPreferences(tweetCachePrefsName, Context.MODE_PRIVATE)

    private fun isFullTweet(t: VxTweet): Boolean {
        val m = t.media_extended?.firstOrNull()
        return !m?.url.isNullOrBlank() && !m?.thumbnail_url.isNullOrBlank()
    }

    private fun cacheTtlFor(t: VxTweet): Long =
        if (isFullTweet(t)) tweetCacheFullTtlMs else tweetCachePartialTtlMs

    // Disk entries are stored as "<epochMs>|<json>" so the timestamp can be read without parsing the JSON.
    private fun readCachedTweet(tweetId: String): VxTweet? {
        val now = System.currentTimeMillis()

        tweetMemCache[tweetId]?.let { (ts, tweet) ->
            if (now - ts < cacheTtlFor(tweet)) return tweet
            tweetMemCache.remove(tweetId)
        }

        val raw = tweetCachePrefs()?.getString(tweetId, null) ?: return null
        val parts = raw.split("|", limit = 2)
        val ts = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val json = parts.getOrNull(1) ?: return null
        val tweet = try {
            mapper.readValue<VxTweet>(json)
        } catch (e: Exception) {
            return null
        }
        if (now - ts >= cacheTtlFor(tweet)) return null

        tweetMemCache[tweetId] = ts to tweet
        return tweet
    }

    private fun writeCachedTweet(tweetId: String, tweet: VxTweet) {
        val now = System.currentTimeMillis()
        tweetMemCache[tweetId] = now to tweet
        try {
            tweetCachePrefs()?.edit()
                ?.putString(tweetId, "$now|${mapper.writeValueAsString(tweet)}")
                ?.apply()
        } catch (e: Exception) {
            // best effort
        }
    }

    // Drops expired entries and, if the cache is still too big, the oldest ones.
    private fun pruneTweetCache() {
        val prefs = tweetCachePrefs() ?: return
        val now = System.currentTimeMillis()
        val remove = mutableListOf<String>()
        val live = mutableListOf<Pair<String, Long>>()

        prefs.all.forEach { (key, value) ->
            val ts = (value as? String)?.substringBefore('|')?.toLongOrNull()
            if (ts == null || now - ts > tweetCacheFullTtlMs) remove.add(key) else live.add(key to ts)
        }
        if (live.size > tweetCacheMaxEntries) {
            live.sortedBy { it.second }
                .take(live.size - tweetCacheMaxEntries)
                .forEach { remove.add(it.first) }
        }
        if (remove.isNotEmpty()) {
            val editor = prefs.edit()
            remove.forEach { editor.remove(it) }
            editor.apply()
        }
    }

    // ---------- Tweet fetching ----------

    // Looks like a normal phone browser; a bare "Mozilla/5.0" is the kind of thing bot filters block.
    private val browserHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
        "Accept" to "application/json,text/plain,*/*",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    // After an HTTP 403/429 a source is skipped for a while, instead of sending ~100 more
    // requests it will refuse (each of which also makes the tiles wait).
    private val blockedBackoffMs = 10L * 60L * 1000L

    @Volatile
    private var vxBlockedUntil = 0L

    @Volatile
    private var fxBlockedUntil = 0L

    private suspend fun fetchVxTweet(username: String, tweetId: String): VxTweet? =
        vxSemaphore.withPermit {
            if (System.currentTimeMillis() < vxBlockedUntil) return@withPermit null
            val fetched = try {
                val vxUrl = "https://api.vxtwitter.com/$username/status/$tweetId"
                var res = app.get(vxUrl, headers = browserHeaders, timeout = lookupTimeoutSec)
                if (res.code == 429) {
                    // Rate limited: back off once and try again.
                    delay(1500)
                    res = app.get(vxUrl, headers = browserHeaders, timeout = lookupTimeoutSec)
                }
                if (res.code == 200) {
                    mapper.readValue<VxTweet>(res.text)
                } else {
                    lastFailure = "vxtwitter HTTP ${res.code}"
                    if (res.code == 403 || res.code == 429) {
                        vxBlockedUntil = System.currentTimeMillis() + blockedBackoffMs
                    }
                    null
                }
            } catch (e: Exception) {
                lastFailure = "vxtwitter ${e.javaClass.simpleName}"
                null
            }
            delay(vxDelayMs)
            fetched
        }

    // FxTwitter has its own JSON shape: tweet.text, tweet.media.videos[], tweet.media.photos[].
    private suspend fun fetchFxTweet(username: String, tweetId: String): VxTweet? =
        vxSemaphore.withPermit {
            if (System.currentTimeMillis() < fxBlockedUntil) return@withPermit null
            val fetched = try {
                val res = app.get(
                    "https://api.fxtwitter.com/$username/status/$tweetId",
                    headers = browserHeaders,
                    timeout = lookupTimeoutSec
                )
                if (res.code != 200) {
                    lastFailure = "fxtwitter HTTP ${res.code}"
                    if (res.code == 403 || res.code == 429) {
                        fxBlockedUntil = System.currentTimeMillis() + blockedBackoffMs
                    }
                    null
                } else {
                    val tweet = mapper.readTree(res.text).path("tweet")
                    val text = tweet.path("text").asText(null)?.takeIf { it.isNotBlank() }
                    val media = tweet.path("media")
                    val list = mutableListOf<VxMedia>()
                    for (v in media.path("videos")) {
                        list.add(
                            VxMedia(
                                type = if (v.path("type").asText() == "gif") "gif" else "video",
                                url = v.path("url").asText(null)?.takeIf { it.isNotBlank() },
                                thumbnail_url = v.path("thumbnail_url").asText(null)
                                    ?.takeIf { it.isNotBlank() }
                            )
                        )
                    }
                    if (list.isEmpty()) {
                        for (p in media.path("photos")) {
                            val purl = p.path("url").asText(null)?.takeIf { it.isNotBlank() }
                            if (purl != null) list.add(VxMedia("photo", null, purl))
                        }
                    }
                    if (list.isEmpty() && text == null) null
                    else VxTweet(list.ifEmpty { null }, null, text)
                }
            } catch (e: Exception) {
                lastFailure = "fxtwitter ${e.javaClass.simpleName}"
                null
            }
            delay(vxDelayMs)
            fetched
        }

    private suspend fun fetchAuthenticatedTweet(tweetId: String): VxTweet? {
        val ctx = com.lagradost.cloudstream3.CloudStreamApp.context ?: return null
        val prefs = raindropPrefs(ctx)
        val authToken = prefs.getString(TWITTER_AUTH_TOKEN_KEY, null)?.takeIf { it.isNotBlank() }
            ?: return null
        val ct0 = prefs.getString(TWITTER_CT0_KEY, null)?.takeIf { it.isNotBlank() }
            ?: return null

        return twSemaphore.withPermit {
            val fetched = try {
                val queryId = "2ICDjqPd81tulZcYrtpTuQ"
                val variables = "{\"tweetId\":\"$tweetId\",\"withCommunity\":false," +
                        "\"includePromotedContent\":false,\"withVoice\":false}"
                val features = "{\"creator_subscriptions_tweet_preview_api_enabled\":true," +
                        "\"tweetypie_unmention_optimization_enabled\":true," +
                        "\"responsive_web_edit_tweet_api_enabled\":true," +
                        "\"graphql_is_translatable_rweb_tweet_is_translatable_enabled\":true," +
                        "\"view_counts_everywhere_api_enabled\":true," +
                        "\"longform_notetweets_consumption_enabled\":true," +
                        "\"responsive_web_twitter_article_tweet_consumption_enabled\":true," +
                        "\"tweet_awards_web_tipping_enabled\":false," +
                        "\"freedom_of_speech_not_reach_fetch_enabled\":true," +
                        "\"standardized_nudges_misinfo\":true," +
                        "\"tweet_with_visibility_results_prefer_gql_limited_actions_policy_enabled\":true," +
                        "\"longform_notetweets_rich_text_read_enabled\":true," +
                        "\"longform_notetweets_inline_media_enabled\":true," +
                        "\"responsive_web_graphql_exclude_directive_enabled\":true," +
                        "\"verified_phone_label_enabled\":false," +
                        "\"responsive_web_media_download_video_enabled\":true," +
                        "\"responsive_web_graphql_skip_user_profile_image_extensions_enabled\":false," +
                        "\"responsive_web_graphql_timeline_navigation_enabled\":true}"

                val url = "https://x.com/i/api/graphql/$queryId/TweetResultByRestId" +
                        "?variables=" + URLEncoder.encode(variables, "UTF-8") +
                        "&features=" + URLEncoder.encode(features, "UTF-8")

                val headers = mapOf(
                    "authorization" to ("Bearer AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6" +
                            "I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA"),
                    "cookie" to "auth_token=$authToken; ct0=$ct0",
                    "x-csrf-token" to ct0,
                    "x-twitter-auth-type" to "OAuth2Session",
                    "x-twitter-active-user" to "yes",
                    "x-twitter-client-language" to "en",
                    "User-Agent" to "Mozilla/5.0"
                )

                val res = app.get(url, headers = headers, timeout = lookupTimeoutSec)
                if (res.code != 200) lastFailure = "X API HTTP ${res.code}"
                val json = res.text
                val root = mapper.readTree(json)
                var tweetNode = root.path("data").path("tweetResult").path("result")
                if (tweetNode.path("__typename").asText() == "TweetWithVisibilityResults") {
                    tweetNode = tweetNode.path("tweet")
                }
                val legacy = tweetNode.path("legacy")
                val text = legacy.path("full_text").asText(null)?.takeIf { it.isNotBlank() }
                val mediaList = legacy.path("extended_entities").path("media")

                val mediaExtended = if (!mediaList.isArray || mediaList.isEmpty) {
                    null
                } else {
                    mediaList.mapNotNull { media ->
                        val type = media.path("type").asText()
                        val thumb = media.path("media_url_https").asText(null)
                        if (type != "video" && type != "animated_gif") {
                            return@mapNotNull if (thumb != null) VxMedia("photo", null, thumb) else null
                        }
                        val variants = media.path("video_info").path("variants")
                        val bestUrl = variants
                            .filter { it.path("content_type").asText() == "video/mp4" }
                            .maxByOrNull { it.path("bitrate").asInt(0) }
                            ?.path("url")?.asText()
                        VxMedia(
                            type = if (type == "animated_gif") "gif" else "video",
                            url = bestUrl,
                            thumbnail_url = thumb
                        )
                    }.ifEmpty { null }
                }

                if (mediaExtended == null && text == null) null
                else VxTweet(mediaExtended, null, text)
            } catch (e: Exception) {
                lastFailure = "X API ${e.javaClass.simpleName}"
                null
            }
            delay(twDelayMs)
            fetched
        }
    }

    private fun isCompleteTweet(t: VxTweet?): Boolean =
        t != null && isFullTweet(t) && !t.text.isNullOrBlank()

    // Fills the gaps of `a` with whatever `b` has (first media item and text).
    private fun mergeTweets(a: VxTweet?, b: VxTweet?): VxTweet? {
        if (a == null) return b
        if (b == null) return a
        val am = a.media_extended?.firstOrNull()
        val bm = b.media_extended?.firstOrNull()
        val media = VxMedia(
            type = am?.type ?: bm?.type,
            url = am?.url?.takeIf { it.isNotBlank() } ?: bm?.url,
            thumbnail_url = am?.thumbnail_url?.takeIf { it.isNotBlank() } ?: bm?.thumbnail_url
        )
        val mediaList = if (media.url == null && media.thumbnail_url == null) null else listOf(media)
        val text = a.text?.takeIf { it.isNotBlank() } ?: b.text
        if (mediaList == null && text == null) return null
        return VxTweet(media_extended = mediaList, mediaURLs = a.mediaURLs ?: b.mediaURLs, text = text)
    }

    // The actual network work. Sources in order: vxtwitter, FxTwitter, then the authenticated
    // X API. Each one is only asked for what the previous ones couldn't provide.
    private suspend fun fetchTweetMediaFromNetwork(username: String, tweetId: String): VxTweet? {
        var result = fetchVxTweet(username, tweetId)
        if (isCompleteTweet(result)) return result

        result = mergeTweets(result, fetchFxTweet(username, tweetId))
        if (isCompleteTweet(result)) return result

        return mergeTweets(result, fetchAuthenticatedTweet(tweetId))
    }

    // Cache-first: memory, then disk, then network. Only real results are stored.
    private suspend fun fetchTweetMedia(tweetUrl: String): VxTweet? {
        val match = tweetRegex.find(tweetUrl) ?: return null
        val (username, tweetId) = match.destructured

        readCachedTweet(tweetId)?.let { return it }

        val lastMiss = tweetMissCache[tweetId]
        if (lastMiss != null && System.currentTimeMillis() - lastMiss < tweetMissTtlMs) return null

        // Lazy so a duplicate created by a race is simply never started.
        val job = inFlight.getOrPut(tweetId) {
            fetchScope.async(start = CoroutineStart.LAZY) {
                try {
                    val result = fetchTweetMediaFromNetwork(username, tweetId)
                    if (result != null) {
                        tweetMissCache.remove(tweetId)
                        writeCachedTweet(tweetId, result)
                    } else {
                        tweetMissCache[tweetId] = System.currentTimeMillis()
                    }
                    result
                } finally {
                    inFlight.remove(tweetId)
                }
            }
        }
        job.start()
        return job.await()
    }

    // ---------- Titles ----------

    // Junk titles Raindrop saves when X is login-walled / age-restricted.
    private val badTitle = Regex(
        "age[- ]?restricted|^\\s*(x|twitter|post|x\\s*\\(formerly twitter\\))\\s*$",
        RegexOption.IGNORE_CASE
    )

    private fun cleanTitle(raw: String?, maxLen: Int = 80): String? {
        if (raw.isNullOrBlank() || badTitle.containsMatchIn(raw)) return null
        val cleaned = raw
            .replace(Regex("https?://\\S+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isBlank()) return null
        return if (cleaned.length > maxLen) cleaned.take(maxLen - 1).trimEnd() + "…" else cleaned
    }

    private fun fallbackTitle(url: String): String {
        val m = tweetRegex.find(url)
        return m?.let { "@${it.groupValues[1]}" } ?: url
    }

    // Raindrop title -> tweet text -> @username
    private fun pickTitle(raindropTitle: String?, tweetText: String?, url: String): String =
        cleanTitle(raindropTitle) ?: cleanTitle(tweetText) ?: fallbackTitle(url)

    // For tweet links, Raindrop's cover is usually a screenshot of X's error/login page
    // ("Not found", "Read more on X"), so only use it for non-tweet links.
    private fun posterFor(link: String, tweet: VxTweet?, cover: String?): String? {
        val thumb = tweet?.media_extended?.firstOrNull()?.thumbnail_url?.takeIf { it.isNotBlank() }
        if (thumb != null) return thumb
        // A thumbnail saved in the bookmark by "save on play".
        if (isTwimgThumb(cover)) return cover
        return if (tweetRegex.containsMatchIn(link)) null else cover?.takeIf { it.isNotBlank() }
    }

    private suspend fun RaindropItem.toSearchResponse(provider: MainAPI): SearchResponse {
        // Don't let one slow tweet hold up the whole shelf. If it times out, the lookup keeps
        // running in the background and the result is cached for the next load.
        // A thumbnail saved by "save on play" means no lookup at all (a cached tweet only gives the title).
        val savedCover = isTwimgThumb(cover)
        val tweet = if (savedCover) {
            tweetIdOf(link)?.let { readCachedTweet(it) }
        } else {
            withTimeoutOrNull(tileFetchTimeoutMs) { fetchTweetMedia(link) }
        }
        if (tweet == null && !savedCover) {
            val id = tweetIdOf(link)
            if (id != null && inFlight.containsKey(id)) {
                lastFailure = "lookups slower than ${tileFetchTimeoutMs / 1000}s"
            }
        }
        val poster = posterFor(link, tweet, cover)

        return provider.newMovieSearchResponse(
            pickTitle(title, tweet?.text, link),
            link,
            TvType.Movie
        ) {
            this.posterUrl = poster
        }
    }

    private suspend fun List<RaindropItem>.toSearchResponses(): List<SearchResponse> = coroutineScope {
        val responses = map { async { it.toSearchResponse(this@RaindropProvider) } }.awaitAll()
        if (debugToasts) {
            val missing = responses.count { it.posterUrl == null }
            if (missing > 0) {
                val reasons = failureCounts.entries
                    .sortedByDescending { it.value.get() }
                    .take(5)
                    .joinToString(", ") { "${it.key} x${it.value.get()}" }
                failureCounts.clear()
                debugToast(
                    "Raindrop: $missing/${responses.size} tiles without thumbnail " +
                            if (reasons.isNotEmpty()) "[$reasons]"
                            else "[no errors: lookups answered but had no thumbnail]"
                )
            }
        }
        responses
    }

    // ---------- Raindrop shelves ----------

    // Raw bookmark list for a shelf. pageIndex is Raindrop's own 0-based page number.
    private suspend fun fetchShelfItems(
        searchQuery: String?,
        perPage: Int,
        pageIndex: Int = 0
    ): List<RaindropItem> {
        val q = searchParam(searchQuery)
        return app.get(
            "$mainUrl/rest/v1/raindrops/0?sort=-created&perpage=$perPage&page=$pageIndex$q",
            headers = authHeaders()
        ).parsedSafe<RaindropListResponse>()?.items ?: emptyList()
    }

    private suspend fun fetchShelf(
        searchQuery: String?,
        perPage: Int,
        pageIndex: Int = 0
    ): List<SearchResponse> =
        fetchShelfItems(searchQuery, perPage, pageIndex).toSearchResponses()

    // Random Picks: one shuffled pool of (row size x max pages) bookmarks, built when the home page
    // loads. Expanding the shelf reads the next slice of the SAME pool, so page 2 never repeats page 1.
    private var randomPool: List<RaindropItem> = emptyList()
    private val randomPoolMutex = Mutex()

    private suspend fun buildRandomPool(): List<RaindropItem> = coroutineScope {
        val pageSize = 50 // Raindrop's maximum per request
        val q = searchParam()
        val total = app.get("$mainUrl/rest/v1/raindrops/0?perpage=1$q", headers = authHeaders())
            .parsedSafe<RaindropListResponse>()?.count ?: 0
        if (total == 0) return@coroutineScope emptyList()

        // The 64 newest bookmarks are what Recently Added shows, so Random Picks skips them.
        val recentCount = recentMaxPages * recentShelfSize
        // A tiny library would leave nothing to pick from, so only skip when there's more than that.
        val skip = if (total > recentCount) recentCount else 0
        val totalPages = ((total - 1) / pageSize) + 1
        val firstPage = skip / pageSize
        // Two distinct random pages: more variety, and the last partial page still gets picked sometimes.
        val pages = (firstPage until totalPages).shuffled().take(2)

        pages.map { p ->
            async {
                val items = app.get(
                    "$mainUrl/rest/v1/raindrops/0?sort=-created&perpage=$pageSize&page=$p$q",
                    headers = authHeaders()
                ).parsedSafe<RaindropListResponse>()?.items ?: emptyList()
                // Position in the newest-first list; drop anything inside the Recently Added range.
                items.filterIndexed { i, _ -> p * pageSize + i >= skip }
            }
        }.awaitAll()
            .flatten()
            .distinctBy { it.id }
            .shuffled()
            .take(shelfRowSize * shelfMaxPages)
    }

    private suspend fun fetchRandomShelf(page: Int): List<SearchResponse> {
        val pool = randomPoolMutex.withLock {
            if (page <= 1 || randomPool.isEmpty()) randomPool = buildRandomPool()
            randomPool
        }
        return pool.drop((page - 1) * shelfRowSize).take(shelfRowSize).toSearchResponses()
    }

    // ---------- Tag pool ----------
    // The tag list is kept in SharedPreferences because `mainPage` is read synchronously
    // (it has to know the shelf names before any request is made).

    private fun readTagPool(): List<String> {
        val ctx = com.lagradost.cloudstream3.CloudStreamApp.context ?: return emptyList()
        val json = raindropPrefs(ctx).getString(tagPoolKey, null) ?: return emptyList()
        return try {
            mapper.readValue<List<String>>(json)
        } catch (e: Exception) {
            emptyList()
        }
    }

    private suspend fun refreshTagPoolIfStale() {
        val ctx = com.lagradost.cloudstream3.CloudStreamApp.context ?: return
        if (raindropToken.isBlank()) return
        val prefs = raindropPrefs(ctx)
        val age = System.currentTimeMillis() - prefs.getLong(tagPoolTsKey, 0L)
        if (readTagPool().isNotEmpty() && age < tagPoolTtlMs) return

        val res = try {
            // /filters (unlike /tags) accepts a search, so tags are counted without xsync videos.
            // An account tag only gets a shelf if it has enough bookmarks of its own.
            app.get("$mainUrl/rest/v1/filters/0?tagsSort=-count${searchParam()}", headers = authHeaders())
                .parsedSafe<RaindropFiltersResponse>()
        } catch (e: Exception) {
            null
        } ?: return

        val names = res.tags.orEmpty()
            .filter { it.count >= tagMinCount && it.id.isNotBlank() && it.id != excludedTag }
            .sortedByDescending { it.count }
            .map { it.id }
            .take(tagPoolMax)
        if (names.isEmpty()) return

        prefs.edit()
            .putString(tagPoolKey, mapper.writeValueAsString(names))
            .putLong(tagPoolTsKey, System.currentTimeMillis())
            .apply()
    }

    /**
     * Called by the plugin at app start. Refreshes the tag list so the tag shelves exist by the
     * time the home page opens, trims the tweet cache, then pre-warms the tweet cache for the
     * shelves that are showing and the ones about to rotate in.
     */
    fun warmUp() {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                refreshTagPoolIfStale()
            } catch (e: Exception) {
                // best effort
            }
            try {
                pruneTweetCache()
            } catch (e: Exception) {
                // best effort
            }
            try {
                prewarmTagShelves()
            } catch (e: Exception) {
                // best effort
            }
        }
    }

    // Index of the current 6-hour window in local time (flips at 00:00, 06:00, 12:00 and 18:00).
    private fun currentTagBucket(): Long {
        val now = System.currentTimeMillis()
        return (now + java.util.TimeZone.getDefault().getOffset(now)) / tagRotationMs
    }

    // Next tag selection given the current one. The list is ordered oldest -> newest.
    //  - No previous selection: pick a full set at random.
    //  - Otherwise: drop the `tagRotateCount` oldest tags (only once the list is full) and fill
    //    the free slots with random tags from the pool that are not showing right now and were
    //    not just dropped (falls back to the whole pool if it is too small for that).
    // Seeded by `bucket`, so the same inputs always give the same result. That is what lets
    // the pre-warm know which tags will rotate in next.
    private fun computeNextSelection(previous: List<String>, pool: List<String>, bucket: Long): List<String> {
        val target = minOf(tagShelfCount, pool.size)
        val rng = kotlin.random.Random(bucket)
        if (previous.isEmpty()) return pool.shuffled(rng).take(target)

        val kept = if (previous.size >= target) {
            previous.takeLast((target - tagRotateCount).coerceAtLeast(0))
        } else {
            previous
        }
        val needed = target - kept.size
        if (needed <= 0) return kept.take(target)

        val fresh = pool.filter { it !in previous }
        val candidates = if (fresh.size >= needed) fresh else pool.filter { it !in kept }
        return kept + candidates.shuffled(rng).take(needed)
    }

    // Which tag shelves to show right now. Within one 6-hour window the selection never changes.
    // When a new window starts, only `tagRotateCount` shelves are swapped (see computeNextSelection),
    // so most shelves keep their already-cached tiles.
    private fun selectedTags(): List<String> {
        val ctx = com.lagradost.cloudstream3.CloudStreamApp.context ?: return emptyList()
        val pool = readTagPool()
        if (pool.isEmpty()) return emptyList()

        val prefs = raindropPrefs(ctx)
        val bucket = currentTagBucket()
        val target = minOf(tagShelfCount, pool.size)

        val previous: List<String> = try {
            prefs.getString(tagSelectionKey, null)
                ?.let { mapper.readValue<List<String>>(it) }
                ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }.filter { it in pool }.distinct()

        // Same window as the stored pick: keep the same shelves.
        if (prefs.getLong(tagSelectionBucketKey, -1L) == bucket && previous.size >= target) {
            return previous.take(target)
        }

        val picked = computeNextSelection(previous, pool, bucket)

        prefs.edit()
            .putString(tagSelectionKey, mapper.writeValueAsString(picked))
            .putLong(tagSelectionBucketKey, bucket)
            .apply()
        return picked
    }

    private fun tagQuery(tag: String): String =
        if (tag.any { it.isWhitespace() }) "#\"$tag\"" else "#$tag"

    // ---------- Background pre-warm ----------

    // Warms the tweet cache for page 1 of every tag shelf on screen, plus the shelves that will
    // rotate in at the next window. Runs slowly on purpose (few workers, small pauses) and stops
    // as soon as vxtwitter and FxTwitter are both rate limiting us.
    private suspend fun prewarmTagShelves() {
        if (raindropToken.isBlank()) return
        val pool = readTagPool()
        if (pool.isEmpty()) return

        val current = selectedTags()
        val incoming = computeNextSelection(current, pool, currentTagBucket() + 1)
            .filter { it !in current }
        val gate = Semaphore(prewarmWorkers)

        for (tag in current + incoming) {
            val items = try {
                fetchShelfItems(tagQuery(tag), tagPageSize, 0)
            } catch (e: Exception) {
                emptyList()
            }
            coroutineScope {
                items.map { item ->
                    async {
                        gate.withPermit {
                            val now = System.currentTimeMillis()
                            val bothBlocked = now < vxBlockedUntil && now < fxBlockedUntil
                            if (!bothBlocked && tweetIdOf(item.link) != null && !isTwimgThumb(item.cover)) {
                                // Cached tweets return instantly; only cold ones touch the network.
                                withTimeoutOrNull(tileFetchTimeoutMs) { fetchTweetMedia(item.link) }
                                delay(prewarmDelayMs)
                            }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    // ---------- Main page ----------

    // One request per shelf, so CloudStream can paginate (expand) each shelf on its own.
    // `data` -> `name` order is the CloudStream convention for mainPageOf.
    // Always 2 fixed shelves + up to tagShelfCount tag shelves = at most 12.
    override val mainPage: List<MainPageData>
        get() {
            val shelves = mutableListOf(
                "recent" to "Recently Added",
                "random" to "Random Picks"
            )
            selectedTags().forEach { tag -> shelves.add("tag:$tag" to tag) }
            return mainPageOf(*shelves.toTypedArray())
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        return when {
            data == "recent" -> {
                if (page == 1) refreshTagPoolIfStale()
                val items = fetchShelf(null, recentShelfSize, page - 1)
                newHomePageResponse(
                    request.name,
                    items,
                    page < recentMaxPages && items.size >= recentShelfSize
                )
            }

            data == "random" -> {
                val items = fetchRandomShelf(page)
                newHomePageResponse(
                    request.name,
                    items,
                    page < shelfMaxPages && items.size >= shelfRowSize
                )
            }

            data.startsWith("tag:") -> {
                val items = fetchShelf(tagQuery(data.removePrefix("tag:")), tagPageSize, page - 1)
                newHomePageResponse(
                    request.name,
                    items,
                    page < tagMaxPages && items.size >= tagPageSize
                )
            }

            else -> newHomePageResponse(request.name, emptyList<SearchResponse>(), false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return fetchShelf(query, 50)
    }

    private suspend fun findRaindropItem(url: String): RaindropItem? {
        suspend fun query(term: String): RaindropItem? {
            val q = URLEncoder.encode(term, "UTF-8")
            return app.get("$mainUrl/rest/v1/raindrops/0?search=$q", headers = authHeaders())
                .parsedSafe<RaindropListResponse>()
                ?.items
                ?.firstOrNull()
        }

        // Search by tweet ID first so tracking params / alternate domains don't break the match,
        // then fall back to the full URL.
        val id = tweetIdOf(url)
        if (id != null) {
            val byId = query(id)
            if (byId != null && tweetIdOf(byId.link) == id) return byId
        }
        return query(url)
    }

    override suspend fun load(url: String): LoadResponse {
        val item = findRaindropItem(url)
        // Video link and thumbnail already saved in the bookmark: no lookup on X needed.
        val savedInBookmark = isTwimgThumb(item?.cover) && storedVideoUrl(item?.note) != null
        val tweet = if (savedInBookmark) {
            tweetIdOf(url)?.let { readCachedTweet(it) }
        } else {
            fetchTweetMedia(url)
        }

        val poster = posterFor(url, tweet, item?.cover)

        return newMovieLoadResponse(
            pickTitle(item?.title, tweet?.text, url),
            url,
            TvType.Movie,
            url
        ) {
            this.posterUrl = poster
            this.plot = item?.excerpt
            this.tags = item?.tags
        }
    }

    // ---------- Save on play ----------

    // Tweet ids whose video link and thumbnail are already saved in the bookmark. Kept so a
    // bookmark is written at most once: about two Raindrop requests per bookmark, ever.
    private val savedPrefsName = "raindrop_saved_videos"
    private val saveBackoffMs = 10L * 60L * 1000L
    private val saving = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var saveBlockedUntil = 0L

    private fun savedPrefs() =
        com.lagradost.cloudstream3.CloudStreamApp.context
            ?.getSharedPreferences(savedPrefsName, Context.MODE_PRIVATE)

    private fun isMarkedSaved(tweetId: String): Boolean = savedPrefs()?.contains(tweetId) == true

    private fun markSaved(tweetId: String) {
        try {
            savedPrefs()?.edit()?.putBoolean(tweetId, true)?.apply()
        } catch (e: Exception) {
            // best effort
        }
    }

    // Plain HTTP PUT, returns the status code.
    private fun putJson(url: String, token: String, json: String): Int {
        val conn = java.net.URI(url).toURL().openConnection() as java.net.HttpURLConnection
        try {
            conn.requestMethod = "PUT"
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            return conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    // Writes the video link (added to the Note on a new line, nothing of yours is replaced)
    // and the thumbnail (Cover) into the bookmark. One try; after any failure it pauses for a
    // while so Raindrop is never hammered.
    private suspend fun saveToBookmark(
        tweetId: String,
        link: String,
        videoUrl: String,
        thumb: String?,
        known: RaindropItem?
    ) {
        if (System.currentTimeMillis() < saveBlockedUntil) return
        if (!saving.add(tweetId)) return
        try {
            val item = known ?: findRaindropItem(link) ?: return
            if (tweetIdOf(item.link) != tweetId) return

            val fields = LinkedHashMap<String, String>()
            if (storedVideoUrl(item.note) == null) {
                val newNote = noteWithVideo(item.note, videoUrl)
                if (newNote != item.note.orEmpty()) fields["note"] = newNote
            }
            if (!thumb.isNullOrBlank() && !isTwimgThumb(item.cover)) fields["cover"] = thumb
            if (fields.isEmpty()) {
                markSaved(tweetId)
                return
            }

            val code = putJson(
                "$mainUrl/rest/v1/raindrop/${item.id}",
                raindropToken,
                mapper.writeValueAsString(fields)
            )
            if (code == 200) markSaved(tweetId)
            else saveBlockedUntil = System.currentTimeMillis() + saveBackoffMs
        } catch (e: Exception) {
            saveBlockedUntil = System.currentTimeMillis() + saveBackoffMs
        } finally {
            saving.remove(tweetId)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val tweetId = tweetIdOf(data)

        // 1. Already looked up on this phone: no network, no Raindrop request.
        var media: VxMedia? = tweetId?.let { readCachedTweet(it) }
            ?.media_extended?.firstOrNull { !it.url.isNullOrBlank() }

        // 2. Otherwise, was the video link saved in the bookmark's Note earlier?
        var item: RaindropItem? = null
        var fromNote = false
        if (media == null) {
            item = findRaindropItem(data)
            val saved = storedVideoUrl(item?.note)
            if (saved != null) {
                media = VxMedia("video", saved, item?.cover?.takeIf { isTwimgThumb(it) })
                fromNote = true
            }
        }

        // 3. Last: ask vxtwitter / FxTwitter / X.
        if (media == null) {
            media = fetchTweetMedia(data)?.media_extended?.firstOrNull { !it.url.isNullOrBlank() }
        }
        val videoUrl = media?.url ?: return false
        val thumb = media?.thumbnail_url

        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = this.name,
                url = videoUrl
            ) {
                this.referer = "https://x.com/"
                this.quality = Qualities.Unknown.value
                this.type = ExtractorLinkType.VIDEO
            }
        )

        // Save once per bookmark, in the background, so playback never waits for it.
        if (tweetId != null && raindropToken.isNotBlank() && !isMarkedSaved(tweetId)) {
            if (fromNote) {
                markSaved(tweetId)
            } else {
                val known = item
                fetchScope.launch { saveToBookmark(tweetId, data, videoUrl, thumb, known) }
            }
        }
        return true
    }
}
