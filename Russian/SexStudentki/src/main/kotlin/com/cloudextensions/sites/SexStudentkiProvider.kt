package com.cloudextensions.sites

import com.cloudextensions.russian.ContentPolicy
import com.cloudextensions.russian.HttpStatus
import com.cloudextensions.russian.Metadata
import com.cloudextensions.russian.Network
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.Playback
import com.cloudextensions.russian.RequestLimits
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import com.cloudextensions.russian.VideoCard
import com.cloudextensions.russian.VideoDetail
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONTokener
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser

private const val RELATED_TIMEOUT_MS = 1_600L
private const val CACHE_MINUTES = 10L
private const val INDEX_TIMEOUT_MS = 8_000L
private const val MAX_INDEX_LENGTH = 12_000_000
private const val VIDEO_SLOT = 5

class SexStudentkiProvider :
    RussianProvider(
        SiteSpec(
            id = "SexStudentki",
            title = "Секс-Студентки",
            origin = "https://sex-studentki.space",
            cards = ".videos-page .video:has(> a[href^=/video/])",
            link = "a[href^=/video/]",
            titleSelector = ".title",
            titleLanguage = "ru",
            detailTitleSelector = ".video-header h1[itemprop=name]",
            tagSelector =
                ".description .tags a.button[href], .description .tags-alt a.button[href]",
            descriptionSelector = ".description-text",
            related = ".videos-page.mini",
            sections =
                listOf(
                    Section("Новинки", "/videos"),
                    Section("Русское", "/rus"),
                    Section("Русское домашнее", "/home-rus"),
                    Section("Русское и разговоры", "/talking-rus"),
                    Section("Красивое", "/hq-porn"),
                    Section("Жёсткое", "/rough"),
                    Section("Мамочки и зрелые", "/milfs"),
                    Section("Измена", "/cheating"),
                    Section("Альтушки", "/alt-girl"),
                    Section("От первого лица", "/pov"),
                    Section("Пары", "/couples"),
                    Section("Домашнее", "/home-porn"),
                    Section("Анал", "/anal"),
                ),
        )
    ) {
    override val requiresListingReview = true
    override val relatedBudgetMillis = RELATED_TIMEOUT_MS
    private val indexLock = Mutex()
    private var savedIndex: Pair<Long, JSONArray>? = null

    override suspend fun page(request: PageRequest): Document {
        val document = super.page(request)
        val expected = request.url.toHttpUrlOrNull() ?: return document
        if (expected.encodedPath.startsWith("/video/")) {
            if (document.attr("data-response-code") in setOf("404", "410")) return document
            if (
                document.selectFirst(spec.detailTitleSelector) == null ||
                    document.selectFirst(".video-page") == null
            ) {
                throw ErrorLoadingException("Видео удалено или недоступно")
            }
            return document
        }
        val actual = document.baseUri().toHttpUrlOrNull() ?: return document
        val next = (actual.queryParameter("page")?.toIntOrNull() ?: 1) + 1
        return document.clone().apply {
            select(".pagination a.pagenav[href]")
                .firstOrNull { link ->
                    val target = link.absUrl("href").toHttpUrlOrNull()
                    target?.host == actual.host &&
                        target.encodedPath == actual.encodedPath &&
                        target.queryParameter("page")?.toIntOrNull() == next
                }
                ?.attr("rel", "next")
        }
    }

    override fun readMetadata(document: Document): VideoDetail {
        val detail = super.readMetadata(document)
        val heading = document.selectFirst("meta[property=og:title]")?.attr("content")
        val title =
            heading?.takeIf(String::isNotBlank)?.let {
                Metadata.title(
                    document.baseUri(),
                    listOf(it),
                    language = spec.titleLanguage,
                    fromDetail = true,
                )
            } ?: detail.title
        return detail.copy(title = title)
    }

    override fun nativeRelatedCards(document: Document): List<VideoCard> =
        document.selectFirst(spec.related)?.let { Metadata.cards(it, relatedSpec) }.orEmpty()

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val term = Metadata.clean(query)
        if (term.isEmpty() || page < 1) return newSearchResponseList(emptyList(), false)
        val index = readSearchIndex()
        val titles = index.getJSONArray(0)
        val ids = index.getJSONArray(1)
        val models = index.getJSONArray(2)
        val modelVideos = index.getJSONArray(VIDEO_SLOT)
        val matches = linkedSetOf<Int>()
        for (i in 0 until titles.length()) {
            if (titles.optString(i).contains(term, ignoreCase = true)) matches += i
        }
        for (i in 0 until models.length()) {
            if (!models.optString(i).contains(term, ignoreCase = true)) continue
            val videos = modelVideos.optJSONArray(i) ?: continue
            for (j in 0 until videos.length()) {
                val position = videos.optInt(j, -1)
                if (position in 0 until titles.length()) matches += position
            }
        }
        val cards =
            matches
                .asSequence()
                .mapNotNull { position ->
                    val id = ids.optLong(position, -1)
                    val title =
                        Metadata.clean(Parser.unescapeEntities(titles.optString(position), false))
                    if (
                        id <= 0 ||
                            title.isBlank() ||
                            !ContentPolicy.accepts(title, source = spec.id)
                    )
                        return@mapNotNull null
                    newMovieSearchResponse(title, "$mainUrl/video/$id", TvType.NSFW) {
                        posterUrl = "$mainUrl/images/$id.webp"
                        posterHeaders = Network.imageHeaders(posterUrl, "$mainUrl/")
                    }
                }
                .drop(
                    ((page.toLong() - 1) * PAGE_SIZE).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                )
                .take(PAGE_SIZE + 1)
                .toList()
        return newSearchResponseList(cards.take(PAGE_SIZE), cards.size > PAGE_SIZE)
    }

    private suspend fun readSearchIndex(): JSONArray =
        indexLock.withLock {
            val now = System.nanoTime()
            savedIndex
                ?.takeIf { now - it.first < TimeUnit.MINUTES.toNanos(CACHE_MINUTES) }
                ?.let {
                    return@withLock it.second
                }
            val shell = page(PageRequest("$mainUrl/search"))
            val script =
                shell
                    .selectFirst("script#search-index[src]")
                    ?.absUrl("src")
                    ?.toHttpUrlOrNull()
                    ?.takeIf {
                        it.isHttps &&
                            it.host == mainUrl.toHttpUrlOrNull()?.host &&
                            it.encodedPath == "/sitemap/search.js"
                    }
                    ?: throw ErrorLoadingException(
                        "Секс-Студентки: сайт не опубликовал поисковый индекс"
                    )
            val index =
                RequestLimits.optional(INDEX_TIMEOUT_MS) {
                    val result = app.get(script.toString(), referer = shell.baseUri())
                    val text =
                        try {
                            if (
                                result.code !in HttpStatus.OK..HttpStatus.SUCCESS_END ||
                                    result.url.toHttpUrlOrNull()?.host != script.host
                            )
                                return@optional null
                            result.text
                        } finally {
                            result.okhttpResponse.close()
                        }
                    val payload = text.trimStart().removePrefix("var search=").trimStart()
                    if (payload.length > MAX_INDEX_LENGTH || !payload.startsWith('['))
                        return@optional null
                    // The JavaScript index escapes some literal ampersands.
                    (JSONTokener(payload.replace("\\&", "&")).nextValue() as? JSONArray)?.takeIf {
                        listOf(0, 1, 2, VIDEO_SLOT).all { slot -> it.optJSONArray(slot) != null }
                    }
                }
                    ?: throw ErrorLoadingException(
                        "Секс-Студентки: не удалось прочитать поисковый индекс"
                    )
            savedIndex = System.nanoTime() to index
            index
        }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = page(PageRequest(data))
        val sources =
            document
                .select(".video-page video#player source[src], .video-page video#player[src]")
                .mapNotNull { it.absUrl("src").toHttpUrlOrNull() }
                .filter {
                    it.isHttps &&
                        it.host == "studentki.cloud" &&
                        it.encodedPath.startsWith("/videos/")
                }
                .distinct()
                .map { Playback.Source(it.toString()) }
        if (sources.isEmpty()) return false
        return Playback.linksFromPage(
            name,
            mainUrl,
            document.baseUri(),
            document,
            sources,
            subtitleCallback,
            callback,
            useResolvedUrl = true,
        )
    }

    private val relatedSpec = spec.copy(cards = ".video:has(> a[href^=/video/])")

    private companion object {
        const val PAGE_SIZE = 24
    }
}
