package com.cloudextensions.sites

import com.cloudextensions.russian.ContentPolicy
import com.cloudextensions.russian.Metadata
import com.cloudextensions.russian.Network
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.Playback
import com.cloudextensions.russian.PosterSource
import com.cloudextensions.russian.RequestLimits
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import com.cloudextensions.russian.Translation
import com.cloudextensions.russian.VideoDetail
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

private const val CACHE_TTL_NS = 300_000_000_000L
private const val REFRESH_AFTER_NS = 30_000_000_000L
private const val HOME_TIMEOUT_MS = 8_000L
private const val MIN_RUSSIAN_TITLES = 6
private const val QUICK_WAIT_MS = 180L
private const val TITLE_WAIT_MS = 2200L
private const val SEARCH_WAIT_MS = 1000L
private const val CATEGORY_WAIT_MS = 650L
private const val DEFAULT_WAIT_MS = 4500L
private const val FETCH_BATCH = 8
private const val SECONDS_PER_HOUR = 3600
private const val SECONDS_PER_MINUTE = 60

private val domashkaCategories =
    listOf(
        Section("Домашнее", "/domashnee-porno/"),
        Section("Русское", "/russkoe/"),
        Section("Любительское с разговорами", "/s-razgovorami/"),
        Section("Частное", "/chastnoe/"),
        Section("Анал", "/anal/"),
        Section("Блондинки", "/blondinki/"),
        Section("Большой член", "/bolshoy-chlen/"),
        Section("Брюнетки", "/bryunetki/"),
        Section("В ванной", "/v-vannoy/"),
        Section("Волосатые", "/volosatye/"),
        Section("Групповое", "/gruppovoe/"),
        Section("Деревенское", "/derevenskoe/"),
        Section("Женский оргазм", "/zhenskiy-orgazm/"),
        Section("Жёсткое", "/zhestkoe/"),
        Section("ЖМЖ", "/zhmzh/"),
        Section("Зрелые", "/zrelye/"),
        Section("Измена", "/izmena/"),
        Section("Короткая стрижка", "/korotkaya-strizhka/"),
        Section("Красивые", "/krasivye/"),
        Section("Красивые попки", "/krasivye-popki/"),
        Section("Красивые сиськи", "/krasivye-siski/"),
        Section("Крупно", "/krupno/"),
        Section("Мамки", "/mamki/"),
        Section("МЖМ", "/mzhm/"),
        Section("Молодые", "/molodye/"),
        Section("Натуральные сиськи", "/naturalnye-siski/"),
        Section("Пьяные", "/pyanye/"),
        Section("Раком", "/rakom/"),
        Section("Рыжие волосы", "/ryzhie-volosy/"),
        Section("С женой", "/s-zhenoy/"),
        Section("Свингеры", "/svingery/"),
        Section("Секс-игрушки", "/seks-igrushki/"),
        Section("Скрытая камера", "/skrytaya-kamera/"),
        Section("Сосёт", "/soset/"),
        Section("Спящие", "/spyaschie/"),
        Section("Стоны", "/stony/"),
        Section("Стоя", "/stoya/"),
    )

private val hiddenHomeCategories =
    setOf("/bryunetki/", "/tolstye/", "/negry/", "/soset/", "/blondinki/", "/bolshoy-chlen/")
private val featuredHomePaths =
    listOf(
        "/zhestkoe/",
        "/derevenskoe/",
        "/spyaschie/",
        "/chastnoe/",
        "/russkoe/",
        "/domashnee-porno/",
        "/pyanye/",
        "/skrytaya-kamera/",
        "/seks-igrushki/",
    )

private object DomashkaHome : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<DomashkaHome>
}

private const val DOMASHKA_HOST = "domashka9.site"

class DomashkaProvider :
    RussianProvider(
        SiteSpec(
            id = "Domashka",
            title = "1. Domashka.live",
            origin = "https://$DOMASHKA_HOST",
            cards = ".thumb[data-vw]:has(a.thumb__preview[href^=/][href$=.html])",
            link = "a.thumb__preview[href]",
            titleSelector = ".thumb__title",
            detailTitleSelector = "main > h1.title",
            titleLanguage = "ru",
            tagSelector = ".split-player__left .tag-list a.tag-list__tag[href]",
            related = ".thumbs.-aside-related, section:has(> h2.title) > .thumbs",
            searchContainer = "main.content__block",
            sections =
                featuredHomePaths.map { path -> domashkaCategories.first { it.path == path } } +
                    listOf(Section("Новинки", "/new/"), Section("Популярное", "/popular/")) +
                    domashkaCategories.filterNot {
                        it.path in hiddenHomeCategories || it.path in featuredHomePaths
                    },
            searchSections = domashkaCategories,
        )
    ),
    PosterSource {
    private data class HomeKey(val path: String, val filtered: Boolean)

    private data class SavedHome(val created: Long, val response: HomePageResponse)

    private val homeCache = ConcurrentHashMap<HomeKey, SavedHome>()
    private val refreshing = ConcurrentHashMap.newKeySet<HomeKey>()
    private val homeRefresh = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page != 1 || spec.sections.none { it.path == request.data })
            return readHome(page, request)
        val key = HomeKey(request.data, ContentPolicy.enabled)
        val cached = homeCache[key]
        val age = cached?.let { System.nanoTime() - it.created }
        if (cached != null && age != null && age < CACHE_TTL_NS) {
            if (age >= REFRESH_AFTER_NS && refreshing.add(key)) {
                homeRefresh.launch {
                    try {
                        RequestLimits.optional(HOME_TIMEOUT_MS) { readHome(1, request) }
                            ?.let { saveHome(key, it) }
                    } finally {
                        refreshing.remove(key)
                    }
                }
            }
            return cached.response
        }
        return readHome(1, request).also { saveHome(key, it) }
    }

    private suspend fun readHome(page: Int, request: MainPageRequest): HomePageResponse =
        withContext(DomashkaHome) {
            val response = super.getMainPage(page, request)
            val rows =
                response.items.map { row ->
                    row.copy(list = row.list.filter { cyrillic.containsMatchIn(it.name) })
                }
            newHomePageResponse(rows, response.hasNext)
        }

    private fun saveHome(key: HomeKey, response: HomePageResponse) {
        if (ContentPolicy.enabled == key.filtered && response.items.any { it.list.isNotEmpty() }) {
            homeCache[key] = SavedHome(System.nanoTime(), response)
        }
    }

    override suspend fun searchRequest(term: String): PageRequest =
        PageRequest(
            mainUrl
                .toHttpUrl()
                .newBuilder()
                .encodedPath("/search/")
                .addQueryParameter("q", term)
                .build()
                .toString()
        )

    private suspend fun fetch(request: PageRequest): Document {
        val address = request.url.toHttpUrl()
        // Saved CloudStream cards can still point at the old, parked domain.
        val url =
            if (address.host.removePrefix("www.") == "domashka.live") {
                address.newBuilder().scheme("https").host(DOMASHKA_HOST).build().toString()
            } else request.url
        return super.page(
            request.copy(
                url = url,
                headers = request.headers + ("Accept-Language" to Network.RUSSIAN_LANGUAGE),
            )
        )
    }

    override suspend fun page(request: PageRequest): Document {
        val original = fetch(request)
        val address = request.url.toHttpUrl()
        val noTrainingMatches =
            address.encodedPath == "/search/" &&
                address.queryParameter("q").equals("обучение", ignoreCase = true) &&
                address.queryParameterNames == setOf("q") &&
                Metadata.emptySearch(original, request)
        val document =
            if (noTrainingMatches) {
                val alternative =
                    address.newBuilder().setQueryParameter("q", "урок").build().toString()
                fetch(request.copy(url = alternative)).clone()
            } else original.clone()
        document.select(".thumb__preview img[src*=/assets/img/no-image.png]").removeAttr("src")
        document.select(".thumb .thumb-tags a.thumb-tags__link[href]").attr("rel", "tag")
        val home = coroutineContext[DomashkaHome.Key] != null
        val listings =
            document.select(
                if (home) spec.cards else ".thumb[data-vw]:has(a.thumb__preview[href^=/ex/])"
            )
        val russianTitles =
            if (home)
                listings.count { card ->
                    cyrillic.containsMatchIn(
                        card.selectFirst(spec.titleSelector)?.text().orEmpty()
                    ) ||
                        cyrillic.containsMatchIn(
                            card.selectFirst(".thumb__preview img[alt]")?.attr("alt").orEmpty()
                        )
                }
            else 0
        val cards =
            listings.mapNotNull { card ->
                val image = card.selectFirst(".thumb__preview img[alt]") ?: return@mapNotNull null
                if (
                    home &&
                        cyrillic.containsMatchIn(
                            card.selectFirst(spec.titleSelector)?.text().orEmpty()
                        )
                )
                    return@mapNotNull null
                val title = Metadata.clean(image.attr("alt"))
                if (
                    title.any { it in 'A'..'Z' || it in 'a'..'z' } &&
                        !cyrillic.containsMatchIn(title)
                )
                    image to title
                else null
            }
        val titles = cards.map { it.second }.distinct()
        if (titles.isEmpty()) return document
        val budget =
            when {
                home -> if (russianTitles >= MIN_RUSSIAN_TITLES) QUICK_WAIT_MS else TITLE_WAIT_MS
                address.encodedPath == "/search/" -> SEARCH_WAIT_MS
                domashkaCategories.any { address.encodedPath.startsWith(it.path) } ->
                    CATEGORY_WAIT_MS
                else -> DEFAULT_WAIT_MS
            }
        val translated =
            RequestLimits.optional(budget) {
                    coroutineScope {
                        titles
                            .chunked(FETCH_BATCH)
                            .map { batch ->
                                async {
                                    val result =
                                        Translation.text(batch.joinToString("\n"), "ru")
                                            ?.lines()
                                            ?.map(String::trim)
                                    if (result == null || result.size != batch.size) emptyList()
                                    else
                                        batch.zip(result).filter { (_, title) ->
                                            cyrillic.containsMatchIn(title)
                                        }
                                }
                            }
                            .awaitAll()
                            .flatten()
                            .toMap()
                    }
                }
                .orEmpty()
        for ((image, title) in cards) {
            translated[title]?.let { image.attr("alt", it) }
        }
        return document
    }

    private fun playerPoster(document: Document): String? =
        document
            .selectFirst("main .split-player__left .player video[poster]")
            ?.absUrl("poster")
            ?.toHttpUrlOrNull()
            ?.takeIf { it.host == "ic.pckcdn.net" && it.encodedPath.startsWith("/i/") }
            ?.let { poster ->
                if (poster.query != null) poster.toString()
                else poster.newBuilder().query("op=t16x9&width=480&c=1").build().toString()
            }

    override suspend fun resolvePoster(
        url: String,
        poster: String?,
        headers: Map<String, String>,
    ): String? = poster ?: playerPoster(fetch(PageRequest(url)))

    override fun readMetadata(document: Document): VideoDetail {
        val detail = super.readMetadata(document)
        val duration =
            document.selectFirst(".post-meta__item:has(.icon-clock)")?.ownText().orEmpty()
        val parts =
            timePart.findAll(duration).associate { match ->
                match.groupValues[2].lowercase().first() to
                    (match.groupValues[1].toLongOrNull() ?: 0)
            }
        val seconds =
            (parts['ч'] ?: 0) * SECONDS_PER_HOUR +
                (parts['м'] ?: 0) * SECONDS_PER_MINUTE +
                (parts['с'] ?: 0)
        val poster =
            Metadata.savedPoster(document.baseUri())?.takeIf { it.contains("width=480") }
                ?: playerPoster(document)
                ?: detail.poster
        if (poster != null) Metadata.rememberPoster(document.baseUri(), poster)
        return detail.copy(
            poster = poster,
            duration = Metadata.timing(seconds.toString()).ifBlank { detail.duration },
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = fetch(PageRequest(data))
        val source =
            document
                .selectFirst("main .split-player__left .player video[src]")
                ?.absUrl("src")
                ?.toHttpUrlOrNull()
                ?.takeIf { it.host == "vc.pckcdn.net" && it.encodedPath.startsWith("/video/") }
        if (source != null) {
            // Short CDN directory IDs can be "AD". The actual player element identifies this as
            // media.
            val url = source.toString()
            val link =
                newExtractorLink(name, name, url, Playback.streamType(url)) {
                    referer = document.baseUri()
                    headers = Network.headers(referer)
                }
            if (Playback.checkDirectLink(link) != false) {
                callback(link)
                return true
            }
        }
        return Playback.linksFromPage(
            name,
            mainUrl,
            document.baseUri(),
            document,
            emptyList(),
            subtitleCallback,
            callback,
        )
    }

    private companion object {
        val cyrillic = Regex("""\p{IsCyrillic}""")
        val timePart = Regex("""(?iu)(\d+)\s*(час\p{L}*|минут\p{L}*|секунд\p{L}*)""")
    }
}
