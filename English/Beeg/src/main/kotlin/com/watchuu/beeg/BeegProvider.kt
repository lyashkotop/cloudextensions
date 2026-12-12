package com.watchuu.beeg

import com.cloudextensions.russian.DetailEnrichment
import com.cloudextensions.russian.Metadata
import com.cloudextensions.russian.Network
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.Playback
import com.cloudextensions.russian.RequestLimits
import com.cloudextensions.russian.SiteSpec
import com.cloudextensions.russian.applyVideoDuration
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

private const val MIN_PAGE_LENGTH = 600
private const val HEAD_LENGTH = 6000
private const val DETAIL_TIMEOUT_MS = 4200L
private const val HTML_WAIT_MS = 1000L
private const val PLAYBACK_TIMEOUT_MS = 28_000L
private const val EMBED_TIMEOUT_MS = 3000L
private const val LISTING_TIMEOUT_MS = 4500L
private const val PLAYER_TIMEOUT_MS = 5500L
private const val MIN_TAG_LENGTH = 3
private const val TAG_LIMIT = 4
private const val API_TIMEOUT_MS = 3500L
private const val JSON_WINDOW = 400

/**
 * beeg.porn — adult tube behind Cloudflare, built from the captured network log (2026-10-29).
 *
 * LISTINGS (this is what was wrong on the home page) The site's own config script declares
 * `URL_LATEST = 'new'` and `URL_BEST = 'best'`, and the capture shows the real paging shape: / →
 * /page/2/ (home, mixed sections) /new/ → /new/2/ … (latest) /trends/ → /trends/2/ /trends/3/ …
 * (capture: /trends/2/, /trends/3/) /best/ → /best/2/ /best/3/ … (capture: /best/, /best/2/,
 * /best/3/) Page 1 has NO "/1/" segment — the old code built /trends/1/ and /best/1/, which the
 * site does not serve. Cards are `span.item`.
 *
 * CARDS link to two different URL shapes: /play/5-<video_id>/<slug>/ (from the home / listing
 * pages) /xid/<video_id>/?e=<encode> (from the search API)
 *
 * STREAMS (this is why only previews played) `e` is the **xvideos embed code**. The full video
 * lives on the xvideos player: https://www.xvideos.com/embedframe/<encode>
 * html5player.setVideoHLS('https://hls-cdn77.xvideos-cdn.com/…/hls_low.m3u8')
 * html5player.setVideoUrlHigh('https://mp4-cdn77.xvideos-cdn.com/…/video_360p.mp4?secure=…')
 * html5player.setVideoUrlLow('https://mp4-cdn77.xvideos-cdn.com/…/video_240p.mp4?secure=…') The old
 * code fetched https://e.xv-cdn.net/?id=…&e=… and regexed it for setVideoHLS — that wrapper page
 * only iframes the player, so the regex never matched and the code fell through to `preview_url`
 * from the metadata API, i.e. a 3-second preview clip. The metadata API
 * (api-search.xv-cdn.net/id/<id>/) is now used ONLY for metadata, never as a playable source, and a
 * preview is clearly labelled as such if nothing better is found.
 */
class BeegProvider : MainAPI() {
    override var mainUrl = "https://beeg.porn"
    override var name = "Beeg.porn"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.NSFW)

    private val searchApiBase = "https://api-search.xv-cdn.net"
    private val nativeSearchBase = "https://search.beeg.porn/api"
    private val cyrillicWord = Regex("[\\u0400-\\u052F]+")
    private val embedBase = "https://e.xv-cdn.net"
    private val xvideosBase = "https://www.xvideos.com"

    private val ua =
        "Mozilla/5.0 (Linux; Android 16; SM-S911B Build/BP4A.251205.006) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/156.0.8078.47 Mobile Safari/537.36"

    private val cfInterceptor by lazy { CloudflareKiller() }

    // "" is the mixed home page; the other three are the site's own listing paths.
    override val mainPage =
        mainPageOf("" to "Home", "new" to "Latest", "trends" to "Trending", "best" to "Best")

    // ── Home page ────────────────────────────────────────────────────────────

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val section = request.data.trim('/')
        val url =
            when {
                section.isEmpty() -> if (page == 1) "$mainUrl/" else "$mainUrl/page/$page/"
                page == 1 -> "$mainUrl/$section/"
                else -> "$mainUrl/$section/$page/"
            }

        val doc = Jsoup.parse(fetchPage(url))
        val items = doc.select("span.item").mapNotNull { it.toSearchResult() }.distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    private suspend fun fetchPage(url: String): String {
        val plain =
            runCatching { app.get(url, headers = mapOf("User-Agent" to ua)).text }.getOrNull()
        if (!looksBroken(plain)) return plain!!
        return runCatching {
                app.get(url, headers = mapOf("User-Agent" to ua), interceptor = cfInterceptor).text
            }
            .getOrNull() ?: plain.orEmpty()
    }

    private fun looksBroken(body: String?): Boolean {
        if (body == null || body.length < MIN_PAGE_LENGTH) return true
        val head = body.take(HEAD_LENGTH)
        return head.contains("Just a moment", ignoreCase = true) ||
            head.contains("challenge-platform") ||
            head.contains("cf_chl_opt") ||
            !head.contains("<html", ignoreCase = true)
    }

    // ── Search ───────────────────────────────────────────────────────────────

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun search(query: String, page: Int): SearchResponseList = coroutineScope {
        val term = query.trim()
        if (term.isBlank() || page < 1)
            return@coroutineScope newSearchResponseList(emptyList(), false)
        val q = URLEncoder.encode(term, "UTF-8").replace("+", "%20")
        val path = "/search/?format=ajax&k=$q&p=$page"
        // The web page prepends the main AJAX matches and appends its own index matches.
        val primary = async { fetchSearch("$searchApiBase$path") }
        val native = async { fetchSearch("$nativeSearchBase$path") }
        val main = primary.await()
        val site = native.await()
        // The upstream AJAX feed returns a broad fallback for unmatched Cyrillic queries.
        val mainItems =
            searchItems(
                main,
                native = false,
                cyrillicWords = cyrillicWord.findAll(term).map { it.value }.toList(),
            )
        val siteItems = searchItems(site, native = true)
        val results = (mainItems + siteItems).distinctBy { it.url }
        val next =
            (mainItems.isNotEmpty() &&
                main?.optInt("max_pages", page)?.let { it > page } == true) ||
                siteItems.isNotEmpty()
        newSearchResponseList(results, results.isNotEmpty() && next)
    }

    private suspend fun fetchSearch(url: String): JSONObject? =
        RequestLimits.optional(LISTING_TIMEOUT_MS) {
            JSONObject(
                app.get(
                        url,
                        headers = mapOf("User-Agent" to ua, "Origin" to mainUrl),
                        referer = "$mainUrl/",
                    )
                    .text
            )
        }

    private fun searchItems(
        response: JSONObject?,
        native: Boolean,
        cyrillicWords: List<String> = emptyList(),
    ): List<SearchResponse> {
        val items = response?.optJSONArray("items") ?: return emptyList()
        val base = mainUrl.toHttpUrlOrNull() ?: return emptyList()
        return (0 until items.length()).mapNotNull { i ->
            val item = items.optJSONObject(i) ?: return@mapNotNull null
            val title =
                Metadata.clean(item.optString("title")).takeIf(Metadata::sourceValue)
                    ?: return@mapNotNull null
            if (cyrillicWords.isNotEmpty()) {
                val labels = listOf(title, item.optString("cats"), item.optString("slug"))
                if (
                    !cyrillicWords.all { word ->
                        labels.any { it.contains(word, ignoreCase = true) }
                    }
                ) {
                    return@mapNotNull null
                }
            }
            val address =
                if (native) {
                    base.resolve(item.optString("url"))?.takeIf {
                        it.host.removePrefix("www.") == base.host.removePrefix("www.") &&
                            (it.encodedPath.startsWith("/play/") ||
                                it.encodedPath.startsWith("/xid/"))
                    }
                } else {
                    val id =
                        item.optString("video_id").takeIf { it.toLongOrNull() != null }
                            ?: return@mapNotNull null
                    base
                        .newBuilder()
                        .encodedPath("/xid/$id/")
                        .apply {
                            item.optString("video_id_encode").takeIf(Metadata::sourceValue)?.let {
                                addQueryParameter("e", it)
                            }
                            item.optString("video_id_xnxx").takeIf(Metadata::sourceValue)?.let {
                                addQueryParameter("xn", it)
                            }
                        }
                        .build()
                } ?: return@mapNotNull null
            newMovieSearchResponse(title, address.toString(), TvType.NSFW) {
                posterUrl = Metadata.imageUrl(mainUrl, item.optString("thumb"))
            }
        }
    }

    // ── Detail ───────────────────────────────────────────────────────────────

    private val detailSpec
        get() =
            SiteSpec(
                "Beeg",
                name,
                mainUrl,
                "span.item",
                "a[href]",
                ".title",
                emptyList(),
                tagSelector = ".lst_tag a.play-tag",
            )

    private val declaredPlayer = Regex("""\bvideo_embed\s*=\s*""")
    private val beegVideoPath = Regex("""^/-0([0-9]{1,15})/?$""")
    private val beegStreamPath = Regex("""^key=[^\s?#]+\.m3u8$""")

    private fun originalVideo(page: String): String? {
        val assignment = declaredPlayer.find(page) ?: return null
        val value =
            try {
                JSONTokener(page.substring(assignment.range.last + 1)).nextValue() as? String
            } catch (_: org.json.JSONException) {
                null
            }
        val player = value?.toHttpUrlOrNull() ?: return null
        return if (player.host == "vp.privatez.link") {
            player.queryParameter("u")?.toHttpUrlOrNull()?.toString()
        } else player.toString()
    }

    private suspend fun detailPage(url: String): String =
        Network.page(PageRequest(url, headers = mapOf("User-Agent" to ua)), mainUrl).outerHtml()

    override suspend fun load(url: String): LoadResponse = coroutineScope {
        val id = Regex("/(?:xid/|play/\\d+-)(\\d+)").find(url)?.groupValues?.get(1)
        val encode =
            url.toHttpUrlOrNull()
                ?.queryParameter("e")
                ?.takeIf { it.matches(Regex("[A-Za-z0-9]+")) }
                .orEmpty()
        val spec = detailSpec
        val html = async { RequestLimits.optional(DETAIL_TIMEOUT_MS) { detailPage(url) }.orEmpty() }
        val meta =
            id?.let {
                RequestLimits.optional(API_TIMEOUT_MS) {
                    val response =
                        app.get(
                            "$searchApiBase/id/$it/?format=ajax&e=$encode",
                            headers = Network.headers(mainUrl),
                        )
                    try {
                        JSONObject(response.text)
                    } finally {
                        response.okhttpResponse.close()
                    }
                }
            }
        val apiTags =
            meta
                ?.optString("cats")
                ?.takeUnless { it == "[]" }
                ?.split(',')
                ?.mapNotNull { Metadata.tag(it.trim().trim('*')) }
                .orEmpty()
        val complete =
            encode.isNotBlank() &&
                Metadata.sourceValue(meta?.optString("title")) &&
                Metadata.sourceValue(meta?.optString("thumb")) &&
                (meta?.optInt("dur") ?: 0) > 0 &&
                apiTags.isNotEmpty()
        val markup =
            if (complete) {
                withTimeoutOrNull(HTML_WAIT_MS) { html.await() } ?: "".also { html.cancel() }
            } else html.await()
        val doc = Jsoup.parse(markup, url)
        val detail = Metadata.detail(doc, spec)
        val title =
            Metadata.title(
                url,
                listOf(
                    meta?.optString("title").orEmpty(),
                    doc.selectFirst("h1")?.text().orEmpty(),
                    doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty(),
                ),
                fromDetail = true,
            )
        if (title.isBlank()) throw ErrorLoadingException("Video metadata is missing")
        val tags =
            apiTags
                .ifEmpty { detail.tags }
                .ifEmpty {
                    RequestLimits.optional(EMBED_TIMEOUT_MS) {
                            val embed = encode.ifBlank { findEncode(markup).orEmpty() }
                            val resolved =
                                if (embed.isBlank()) emptyList()
                                else DetailEnrichment.xvideosTags(embed, spec, budget = 2200)
                            resolved.ifEmpty {
                                originalVideo(markup)
                                    ?.let { source ->
                                        val original = Network.page(PageRequest(source), url)
                                        Metadata.detail(original, spec.copy(tagSelector = "")).tags
                                    }
                                    .orEmpty()
                            }
                        }
                        .orEmpty()
                }
        val related = meta?.optJSONArray("related")
        val recommendations =
            if (related == null) emptyList()
            else
                (0 until related.length()).mapNotNull { i ->
                    val item = related.optJSONObject(i) ?: return@mapNotNull null
                    val rid = item.optString("video_id")
                    val label = item.optString("title")
                    val e = item.optString("video_id_encode")
                    if (rid.isBlank() || label.isBlank()) return@mapNotNull null
                    newMovieSearchResponse(label, "$mainUrl/xid/$rid/?e=$e", TvType.NSFW) {
                        posterUrl = Metadata.imageUrl(mainUrl, item.optString("thumb"))
                    }
                }
        newMovieLoadResponse(title, url, TvType.NSFW, url) {
            posterUrl = Metadata.choosePoster(url, meta?.optString("thumb"), detail.poster)
            plot = detail.description
            this.tags = tags
            this.recommendations = recommendations
            val seconds = meta?.optInt("dur", 0) ?: 0
            applyVideoDuration(if (seconds > 0) seconds.toString() else detail.duration)
        }
    }

    // ── Streams ──────────────────────────────────────────────────────────────

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val videoId =
            Regex("""/xid/(\d+)/""").find(data)?.groupValues?.get(1)
                ?: Regex("""/play/\d+-(\d+)/""").find(data)?.groupValues?.get(1)
        val fromSearch = Regex("""[?&]e=([A-Za-z0-9]+)""").find(data)?.groupValues?.get(1)
        val pending = mutableMapOf<String, ExtractorLink>()

        // A search result with an XVideos ID can play directly without opening the catalogue.
        val catalogueCard = data.toHttpUrlOrNull()?.encodedPath?.startsWith("/play/") == true
        if (
            !catalogueCard &&
                fromSearch != null &&
                playFromEmbedframe(fromSearch, data, pending, callback)
        )
            return true

        val pageHtml =
            if (catalogueCard || fromSearch == null) {
                RequestLimits.optional(PLAYER_TIMEOUT_MS) { detailPage(data) }
            } else null
        val original = pageHtml?.let(::originalVideo)
        suspend fun playPartner(url: String): Boolean =
            try {
                // The partner resolver can use Android WebView after checking the published HTML.
                RequestLimits.optional(PLAYBACK_TIMEOUT_MS) {
                    Playback.confirmedLinks(name, data, url, subtitleCallback, callback)
                } == true
            } catch (_: NotImplementedError) {
                false
            }
        if (original != null && (playFromBeegVideo(original, callback) || playPartner(original)))
            return true

        val encode = fromSearch ?: pageHtml?.let(::findEncode)
        if (encode != null) {
            if (
                (catalogueCard || encode != fromSearch) &&
                    playFromEmbedframe(encode, data, pending, callback)
            )
                return true
            if (videoId != null && playFromWrapper(videoId, encode, data, pending, callback))
                return true
            val embedPage = DetailEnrichment.xvideosPage(encode)
            if (original == null && embedPage != null && playPartner(embedPage)) return true
        }

        // If the page omits its embed code, resolve it through the site's search API.
        if (videoId != null) {
            val resolved = findEncodeViaSearch(videoId, pageHtml, data)?.takeUnless { it == encode }
            if (
                resolved != null &&
                    (playFromEmbedframe(resolved, data, pending, callback) ||
                        playFromWrapper(videoId, resolved, data, pending, callback))
            )
                return true
        }

        if (pending.isNotEmpty()) {
            pending.values.forEach(callback)
            return true
        }

        // Expose the site's preview with its own label.
        val preview =
            videoId
                ?.let { id ->
                    RequestLimits.optional(EMBED_TIMEOUT_MS) {
                        app.get("$searchApiBase/id/$id/?format=ajax&e=${encode ?: ""}").text
                    }
                }
                ?.let { Regex(""""preview_url"\s*:\s*"([^"]+)"""").find(it)?.groupValues?.get(1) }
                ?.replace("\\/", "/")

        if (!preview.isNullOrBlank()) {
            callback.invoke(
                newExtractorLink(name, "$name (preview only)", preview, ExtractorLinkType.VIDEO) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                }
            )
            return true
        }
        return false
    }

    private suspend fun playFromBeegVideo(
        player: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val address = player.toHttpUrlOrNull() ?: return false
        if (!address.isHttps || address.host !in setOf("beeg.link", "beeg.com")) return false
        val id = beegVideoPath.matchEntire(address.encodedPath)?.groupValues?.get(1) ?: return false
        val publisher = "https://beeg.com"
        val referer = publisher + address.encodedPath
        val path =
            RequestLimits.optional(LISTING_TIMEOUT_MS) {
                    app.get(
                            "https://store.externulls.com/video/play_url/$id",
                            headers = mapOf("Origin" to publisher),
                            referer = referer,
                        )
                        .okhttpResponse
                        .use { response ->
                            if (response.isSuccessful) response.body?.string()?.trim() else null
                        }
                }
                ?.takeIf(beegStreamPath::matches) ?: return false
        // The public player supplies the signed path. Keep it unchanged.
        val link =
            newExtractorLink(name, name, "https://video.beeg.com/$path", ExtractorLinkType.M3U8) {
                this.referer = referer
            }
        if (Playback.checkDirectLink(link) != true) return false
        callback(link)
        return true
    }

    /** https://www.xvideos.com/embedframe/<encode> — the real player page. */
    private suspend fun playFromEmbedframe(
        encode: String,
        referer: String,
        pending: MutableMap<String, ExtractorLink>,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val html =
            RequestLimits.optional(PLAYER_TIMEOUT_MS) {
                app.get(
                        "$xvideosBase/embedframe/$encode",
                        headers = mapOf("User-Agent" to ua),
                        referer = referer,
                    )
                    .text
            } ?: return false
        return emitPlayerSources(html, pending, callback)
    }

    /** https://e.xv-cdn.net/?id=…&e=… → iframe to the proxied player → same config. */
    private suspend fun playFromWrapper(
        videoId: String,
        encode: String,
        referer: String,
        pending: MutableMap<String, ExtractorLink>,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val wrapper =
            RequestLimits.optional(PLAYER_TIMEOUT_MS) {
                app.get(
                        "$embedBase/?id=$videoId&e=$encode",
                        headers = mapOf("User-Agent" to ua),
                        referer = referer,
                        interceptor = cfInterceptor,
                    )
                    .text
            } ?: return false

        val playerUrl =
            Regex("""<iframe[^>]+src=["']([^"']*embedframe[^"']*)["']""", RegexOption.IGNORE_CASE)
                .find(wrapper)
                ?.groupValues
                ?.get(1)
                ?.replace("&amp;", "&")
                ?: Regex("""(https?://[^"'\s<>]*embedframe/[^"'\s<>]+)""")
                    .find(wrapper)
                    ?.groupValues
                    ?.get(1)
                    ?.replace("&amp;", "&")

        if (playerUrl != null) {
            val html =
                RequestLimits.optional(PLAYER_TIMEOUT_MS) {
                    app.get(
                            if (playerUrl.startsWith("http")) playerUrl
                            else "$xvideosBase/embedframe/$encode",
                            headers = mapOf("User-Agent" to ua),
                            referer = referer,
                        )
                        .text
                }
            if (html != null && emitPlayerSources(html, pending, callback)) return true
        }

        // The wrapper page itself sometimes carries the config inline.
        return emitPlayerSources(wrapper, pending, callback)
    }

    /** Reads html5player.setVideoHLS / setVideoUrlHigh / setVideoUrlLow out of the player page. */
    private suspend fun emitPlayerSources(
        html: String,
        pending: MutableMap<String, ExtractorLink>,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = coroutineScope {
        if (html.isBlank()) return@coroutineScope false
        val referer = "$xvideosBase/"

        val variants =
            listOf(
                Triple("HLS", ExtractorLinkType.M3U8, Qualities.Unknown),
                Triple("UrlHigh", ExtractorLinkType.VIDEO, Qualities.P360),
                Triple("UrlLow", ExtractorLinkType.VIDEO, Qualities.P240),
            )
        val links =
            variants
                .mapNotNull { (setter, type, streamQuality) ->
                    val url =
                        Regex("""setVideo$setter\(['"]([^'"]+)['"]\)""")
                            .find(html)
                            ?.groupValues
                            ?.get(1)
                            ?.toHttpUrlOrNull()
                            ?.toString() ?: return@mapNotNull null
                    newExtractorLink(name, name, url, type) {
                        this.referer = referer
                        quality = streamQuality.value
                        headers = mapOf("User-Agent" to ua)
                    }
                }
                .distinctBy { it.url }
        val checked =
            links.map { link -> async { link to Playback.checkDirectLink(link) } }.awaitAll()
        for ((link, available) in checked) {
            if (available == null) pending[link.url] = link else pending.remove(link.url)
            if (available == true) callback(link)
        }
        checked.any { it.second == true }
    }

    private fun findEncode(html: String): String? =
        Regex("""embedframe/([A-Za-z0-9]{6,20})""").find(html)?.groupValues?.get(1)
            ?: Regex("""[?&]e=([A-Za-z0-9]{8,14})""").find(html)?.groupValues?.get(1)
            ?: Regex(""""video_id_encode"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)

    /**
     * /play/ URLs only carry the numeric id. The site's search API returns `video_id_encode` for
     * every hit, so search by the video title and pick the row with the same video_id.
     */
    private suspend fun findEncodeViaSearch(
        videoId: String,
        pageHtml: String?,
        data: String,
    ): String? {
        val title =
            pageHtml?.let { Jsoup.parse(it).selectFirst("h1")?.text() }?.trim()?.ifBlank { null }
                ?: titleFromUrl(data)

        val words =
            title
                .split(Regex("\\s+"))
                .filter { it.length > MIN_TAG_LENGTH }
                .take(TAG_LIMIT)
                .joinToString(" ")
                .ifBlank {
                    return null
                }

        val q = URLEncoder.encode(words, "UTF-8").replace("+", "%20")
        val json =
            RequestLimits.optional(API_TIMEOUT_MS) {
                app.get(
                        "$searchApiBase/search/?format=ajax&k=$q&p=1",
                        headers = mapOf("User-Agent" to ua),
                    )
                    .text
            } ?: return null

        // Items contain nested objects, so read a window after the matching video_id instead.
        val hit = Regex(""""video_id"\s*:\s*"?$videoId"?\s*,""").find(json) ?: return null
        val chunk = json.substring(hit.range.last, minOf(json.length, hit.range.last + JSON_WINDOW))
        return Regex(""""video_id_encode"\s*:\s*"([^"]+)"""").find(chunk)?.groupValues?.get(1)
    }

    // ── Cards ────────────────────────────────────────────────────────────────

    private fun Element.toSearchResult(): SearchResponse? {
        val a = selectFirst("a[href]") ?: return null
        val href = a.attr("href").trim()
        if (href.isBlank() || href.startsWith("#") || href.startsWith("javascript")) return null

        val url = if (href.startsWith("http")) href else fixUrl(href)
        // Only video pages: /play/5-<id>/<slug>/ or /xid/<id>/?e=…
        if (!url.contains("/play/") && !url.contains("/xid/")) return null

        val title =
            sequenceOf(
                    a.attr("title").trim(),
                    selectFirst(".title")?.text()?.trim(),
                    selectFirst("span.title")?.text()?.trim(),
                    selectFirst("img[alt]")?.attr("alt")?.trim(),
                    titleFromUrl(url),
                )
                .firstOrNull { !it.isNullOrBlank() } ?: return null

        val img = selectFirst("img")
        val poster =
            fixUrlNull(
                img?.attr("data-src")?.takeIf { it.isNotBlank() }
                    ?: img?.attr("src")?.takeIf { it.isNotBlank() }
            )

        return newMovieSearchResponse(title.trim(), url, TvType.NSFW) { this.posterUrl = poster }
    }

    /** /play/5-6623078/gina-gerson/ → "gina gerson" */
    private fun titleFromUrl(url: String): String {
        val slug = url.substringBefore('?').trimEnd('/').substringAfterLast('/')
        val cleaned = slug.replace(Regex("^\\d+-"), "")
        return cleaned.replace("-", " ").trim().ifBlank { "Video" }
    }
}
