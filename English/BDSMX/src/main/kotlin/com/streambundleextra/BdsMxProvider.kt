package com.streambundleextra

import com.cloudextensions.russian.ContentPolicy
import com.cloudextensions.russian.KvsUrls
import com.cloudextensions.russian.Metadata
import com.cloudextensions.russian.Network
import com.cloudextensions.russian.RequestLimits
import com.cloudextensions.russian.SearchMetadataSource
import com.cloudextensions.russian.SearchPolicy
import com.cloudextensions.russian.VideoDetail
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
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLEncoder
import okio.ByteString.Companion.decodeBase64
import org.json.JSONArray
import org.json.JSONObject

private const val RELATED_TIMEOUT_MS = 950L

/** The public site is JavaScript-only; use its declared catalogue and metadata endpoints. */
class BdsMxProvider : MainAPI(), SearchPolicy, SearchMetadataSource {
    override var name = "BDSMX"
    override var mainUrl = "https://bdsmx.tube"
    override var lang = "en"
    override val supportedTypes = setOf(TvType.NSFW)
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val hasQuickSearch = false
    override val requiresListingReview = true
    override val mainPage = mainPageOf("latest-updates" to "Videos", "top-rated" to "Top rated")

    private suspend fun json(url: String) =
        JSONObject(
            app.get(
                    url,
                    headers =
                        Network.headers(mainUrl) +
                            mapOf(
                                "Cookie" to "kt_lang=ru",
                                "Accept-Language" to Network.RUSSIAN_LANGUAGE,
                            ),
                )
                .text
        )

    private fun label(item: JSONObject, key: String): String =
        listOf(item.optString(key + "_ru"), item.optString(key + "_en"), item.optString(key))
            .firstOrNull(Metadata::sourceValue)
            .orEmpty()

    private fun tags(item: JSONObject): List<String> {
        fun labels(raw: Any?): List<String> =
            when (raw) {
                is JSONObject ->
                    raw.keys()
                        .asSequence()
                        .mapNotNull { key ->
                            val v = raw.opt(key)
                            when (v) {
                                is JSONObject -> label(v, "title")
                                is String -> v
                                else -> null
                            }
                        }
                        .toList()
                is JSONArray ->
                    (0 until raw.length()).mapNotNull { i ->
                        val v = raw.opt(i)
                        when (v) {
                            is JSONObject -> label(v, "title")
                            is String -> v
                            else -> null
                        }
                    }
                else -> emptyList()
            }
        val raw = item.opt("tags")
        val tags = if (raw is String) raw.split(',') else labels(raw)
        val categories = labels(item.opt("categories"))
        val encoded =
            item.optString("categories_data").takeIf { it.startsWith("{") || it.startsWith("[") }
        val extra =
            try {
                encoded?.let { labels(org.json.JSONTokener(it).nextValue()) }.orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
        return (tags + categories + extra)
            .mapNotNull(Metadata::tag)
            .filterNot { it.all(Char::isDigit) }
            .distinct()
    }

    private fun image(item: JSONObject) =
        listOf("scr", "thumbsrc", "thumb", "poster")
            .mapNotNull { Metadata.imageUrl(mainUrl, item.optString(it)) }
            .firstOrNull()

    private fun card(item: JSONObject): SearchResponse? {
        val id = item.optString("video_id")
        val title = label(item, "title")
        if (
            id.isBlank() ||
                title.isBlank() ||
                !ContentPolicy.accepts(title, tags(item), source = "BDSMX")
        )
            return null
        val url = "$mainUrl/video/$id/${item.optString("dir")}/"
        return newMovieSearchResponse(Metadata.title(url, listOf(title)), url, TvType.NSFW) {
            posterUrl = image(item)
            posterHeaders = Network.headers(mainUrl)
        }
    }

    private suspend fun catalogue(
        query: String,
        page: Int,
        sort: String = "relevance",
    ): SearchResponseList {
        val q = URLEncoder.encode(query, "UTF-8")
        val endpoint =
            if (query.isBlank()) "$mainUrl/api/json/videos2/86400/str/$sort/60/..$page.all...json"
            else "$mainUrl/api/videos2.php?params=86400/str/relevance/60/search..$page.all..&s=$q"
        val payload = json(endpoint)
        val videos = payload.optJSONArray("videos") ?: JSONArray()
        val cards =
            (0 until videos.length())
                .mapNotNull { videos.optJSONObject(it)?.let(::card) }
                .distinctBy { it.url }
        return newSearchResponseList(cards, page < payload.optInt("pages", page))
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val results = catalogue("", page, request.data)
        return newHomePageResponse(request.name, results.items, results.hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun search(query: String, page: Int): SearchResponseList =
        if (query.isBlank()) newSearchResponseList(emptyList(), false) else catalogue(query, page)

    override suspend fun searchMetadata(url: String): VideoDetail {
        val id =
            Regex("/video/(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull()
                ?: throw ErrorLoadingException("Invalid video ID")
        val item =
            json("$mainUrl/api/json/video/86400/${KvsUrls.videoBucket(id)}/$id.json")
                .optJSONObject("video") ?: throw ErrorLoadingException("Video metadata is missing")
        val title = label(item, "title")
        val labels = tags(item)
        val description = label(item, "description")
        if (!ContentPolicy.accepts(title, labels, description, source = "BDSMX")) {
            throw ErrorLoadingException("Video hidden by category filter")
        }
        if (title.isBlank()) throw ErrorLoadingException("Video title is missing")
        return VideoDetail(
            title,
            image(item),
            description,
            labels,
            item.optString("duration"),
            null,
        )
    }

    override suspend fun load(url: String): LoadResponse {
        val detail = searchMetadata(url)
        val related =
            RequestLimits.optional(RELATED_TIMEOUT_MS) {
                    detail.tags.firstOrNull()?.let {
                        catalogue(it, 1).items.filter { card -> card.url != url }
                    }
                }
                .orEmpty()
        return newMovieLoadResponse(
            Metadata.title(url, listOf(detail.title), fromDetail = true),
            url,
            TvType.NSFW,
            url,
        ) {
            posterUrl = detail.poster
            posterHeaders = Network.headers(mainUrl)
            plot = detail.description
            tags = detail.tags
            recommendations = related
            applyVideoDuration(detail.duration)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val id = Regex("/video/(\\d+)").find(data)?.groupValues?.get(1) ?: return false
        val text =
            app.get(
                    "$mainUrl/api/videofile.php?video_id=$id&lifetime=8640000",
                    headers = Network.headers(data),
                )
                .text
        val files = JSONArray(text)
        var count = 0
        val alphabet = "АВСDЕFGHIJKLМNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789.,~"
        for (i in 0 until files.length()) {
            val item = files.optJSONObject(i) ?: continue
            val encoded = item.optString("video_url")
            if (encoded.isBlank()) continue
            val normalized =
                encoded
                    .map { c ->
                        val n = alphabet.indexOf(c)
                        if (n < 0) ""
                        else
                            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/="[n]
                                .toString()
                    }
                    .joinToString("")
            val path =
                try {
                    normalized.decodeBase64()?.utf8() ?: continue
                } catch (_: Exception) {
                    continue
                }
            val url = java.net.URI(mainUrl).resolve(path).toString()
            if (!url.startsWith("http")) continue
            callback(
                com.lagradost.cloudstream3.utils.newExtractorLink(
                    name,
                    name,
                    url,
                    com.lagradost.cloudstream3.utils.INFER_TYPE,
                ) {
                    referer = data
                    headers = Network.headers(data)
                }
            )
            count++
        }
        return count > 0
    }
}
