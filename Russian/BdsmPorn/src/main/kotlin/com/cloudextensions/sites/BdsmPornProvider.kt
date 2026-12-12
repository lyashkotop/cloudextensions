package com.cloudextensions.sites

import com.cloudextensions.russian.ContentPolicy
import com.cloudextensions.russian.Metadata
import com.cloudextensions.russian.Network
import com.cloudextensions.russian.OfflineCatalogue
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.Playback
import com.cloudextensions.russian.RECOMMENDATION_LIMIT
import com.cloudextensions.russian.RequestLimits
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.SearchListingEvidence
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import com.cloudextensions.russian.SparseFirstPage
import com.cloudextensions.russian.VideoDetail
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

private const val FIRST_PAGE_REVIEW_TARGET = 12
private const val OFFLINE_PAGE_SIZE = 24
private const val CACHE_TTL_NS = 300_000_000_000L
private const val SEARCH_REQUEST_MS = 2300L
private const val SEARCH_PAGE_LIMIT = 4
private const val RELATED_LIMIT = 4

private const val SEARCH_BATCH_SIZE = 20
private const val SPARSE_SEARCH_TARGET = 8
private const val SEARCH_SECTION_LOOKAHEAD = 3
private const val SECTION_START_DELAY_MS = 2_600L
private const val SEARCH_TIMEOUT_MS = 14_000L
private const val HOME_FIRST_PAGE_TIMEOUT_MS = 2_500L
private const val HOME_NEXT_PAGE_TIMEOUT_MS = 6_000L
private val searchFeed = Section("Подборка", "/videos/feed")
private const val NATIVE_RESULTS = ".search-result-native"

class BdsmPornProvider :
    RussianProvider(
        SiteSpec(
            id = "BdsmPorn",
            title = "1. BDSM-Porn.cc",
            origin = "https://ru.bdsm-porn.cc",
            cards = ".video:has(> a[href*=/video/])",
            link = "a[href*=/video/]",
            titleSelector = "h3 .title",
            searchContainer = NATIVE_RESULTS,
            detailTitleSelector = ".video-header h1",
            titleLanguage = "ru",
            tagSelector = ".description .tags a[href], .description .tags-alt a[href]",
            related = ".video-page .videos-page",
            sections =
                listOf(
                    Section("Новинки", "/videos"),
                    Section("В тренде", "/videos/trending"),
                    Section("БДСМ", "/bdsm"),
                    Section("Порка", "/spanking"),
                    Section("Связывание", "/bondage"),
                    Section("Садомазо", "/sadomaso"),
                ),
            searchSections =
                listOf(
                    Section("Фистинг", "/fisting"),
                    Section("Групповое", "/group"),
                    Section("Секс-игрушки", "/sex-toys"),
                ),
        )
    ),
    OfflineCatalogue {
    override val firstPageReviewTarget = FIRST_PAGE_REVIEW_TARGET
    override val sparseFirstPage =
        SparseFirstPage(
            minimum = SPARSE_SEARCH_TARGET,
            retryBudgetMs = 4_400L,
            relatedReserveMs = 4_000L,
        )
    override val requiresListingReview = true

    override suspend fun searchRequest(term: String): PageRequest =
        PageRequest(
            mainUrl
                .toHttpUrl()
                .newBuilder()
                .encodedPath("/search")
                .query(null)
                .addQueryParameter("q", term)
                .build()
                .toString()
        )

    private data class SavedSection(val timestamp: Long, val response: HomePageResponse)

    private val savedSections = ConcurrentHashMap<Pair<String, Int>, SavedSection>()

    private val categories by lazy {
        val rows = JSONArray(BdsmOfflineData.categories)
        (0 until rows.length()).associate {
            val row = rows.getJSONArray(it)
            row.getString(0) to row.getString(1)
        }
    }
    private val offlineListings by lazy { JSONObject(BdsmOfflineData.listings) }
    private val offlineVideoRecords by lazy { JSONArray(BdsmOfflineData.videos) }
    private val homeSections = spec.sections + searchFeed
    private val archivedHomeSections = ConcurrentHashMap.newKeySet<String>()
    override val mainPage =
        homeSections.map { MainPageData(it.name, it.path) } +
            MainPageData("Все категории", "/categories")

    private fun categoryAddress(path: String) =
        mainUrl
            .toHttpUrl()
            .newBuilder()
            .encodedPath("/categories")
            .addQueryParameter("offline", path)
            .build()
            .toString()

    private fun categoryPath(url: String): String? =
        url.toHttpUrlOrNull()?.let { address ->
            if (address.host != mainUrl.toHttpUrl().host || address.encodedPath != "/categories")
                null
            else address.queryParameter("offline")?.takeIf(categories::containsKey)
        }

    override fun isOfflineCategory(url: String): Boolean = categoryPath(url) != null

    private fun categoryCard(path: String) =
        newMovieSearchResponse(categories.getValue(path), categoryAddress(path), TvType.NSFW)

    private fun offlineVideos(path: String): List<SearchResponse> {
        val rows = offlineListings.optJSONArray(path) ?: return emptyList()
        return (0 until rows.length()).mapNotNull {
            val row = offlineVideoRecords.getJSONArray(rows.getInt(it))
            val title = row.getString(1)
            val labels = row.getJSONArray(2)
            val tags = (0 until labels.length()).map(labels::getString)
            if (
                !ContentPolicy.accepts(
                    title,
                    tags + listOfNotNull(categories[path]),
                    source = spec.id,
                )
            )
                null
            else newMovieSearchResponse(title, mainUrl + row.getString(0), TvType.NSFW)
        }
    }

    override suspend fun savedVideo(url: String): LoadResponse? {
        val index =
            (0 until offlineVideoRecords.length()).firstOrNull {
                mainUrl + offlineVideoRecords.getJSONArray(it).getString(0) == url
            } ?: return null
        val row = offlineVideoRecords.getJSONArray(index)
        val title = row.getString(1)
        val labels = row.getJSONArray(2)
        val tags = (0 until labels.length()).map(labels::getString)
        if (!ContentPolicy.accepts(title, tags, source = spec.id)) return null
        val related =
            offlineListings
                .keys()
                .asSequence()
                .filter { path ->
                    val ids = offlineListings.getJSONArray(path)
                    (0 until ids.length()).any { ids.getInt(it) == index }
                }
                .flatMap { offlineVideos(it).asSequence() }
                .filter { it.url != url }
                .distinctBy { Metadata.catalogueKey(spec.id, it.url) }
                .take(RECOMMENDATION_LIMIT)
                .toList()
        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.tags = tags
            plot =
                "Карточка из сохранённого каталога. Сайт ограничил доступ, воспроизведение не подтверждено."
            recommendations = related
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page < 1) return newHomePageResponse(emptyList(), false)
        if (request.data == "/categories") {
            if (page != 1) return newHomePageResponse(emptyList(), false)
            val items = categories.keys.map(::categoryCard)
            return newHomePageResponse(request.name, items, hasNext = false)
        }
        val section = request.data
        if (homeSections.any { it.path == section }) {
            if (page == 1) {
                val live =
                    RequestLimits.optional(HOME_FIRST_PAGE_TIMEOUT_MS) {
                        super.getMainPage(page, request)
                    }
                if (live != null && live.items.any { it.list.isNotEmpty() }) {
                    archivedHomeSections.remove(section)
                    return live
                }
                archivedHomeSections.add(section)
            } else if (section !in archivedHomeSections) {
                return RequestLimits.required("Главная", HOME_NEXT_PAGE_TIMEOUT_MS) {
                    super.getMainPage(page, request)
                }
            }
        }
        val path = categoryPath(section) ?: section
        val all = offlineVideos(path)
        if (all.isEmpty() && page == 1 && path in categories) {
            return newHomePageResponse(request.name, listOf(categoryCard(path)), hasNext = false)
        }
        val offset = (page - 1L) * OFFLINE_PAGE_SIZE
        if (offset >= all.size) return newHomePageResponse(emptyList(), false)
        return newHomePageResponse(
            request.name,
            all.drop(offset.toInt()).take(OFFLINE_PAGE_SIZE),
            hasNext = offset + 24 < all.size,
        )
    }

    override suspend fun load(url: String): LoadResponse {
        val path = categoryPath(url) ?: return super.load(url)
        val items = offlineVideos(path)
        return newMovieLoadResponse(categories.getValue(path), url, TvType.NSFW, url) {
            plot =
                if (items.isEmpty()) "В сохранённой категории нет доступных карточек."
                else "Сохранённые карточки категории доступны в разделе «Похожие»."
            recommendations = items
        }
    }

    private suspend fun liveSectionPage(page: Int, request: MainPageRequest): HomePageResponse {
        val listing = super.getMainPage(page, request)
        if (
            page in 1..SEARCH_PAGE_LIMIT &&
                (request.data == searchFeed.path ||
                    spec.sections.any { it.path == request.data }) &&
                listing.items.any { it.list.isNotEmpty() }
        ) {
            savedSections[request.data to page] = SavedSection(System.nanoTime(), listing)
        }
        return listing
    }

    override suspend fun search(query: String, page: Int): SearchResponseList = coroutineScope {
        val term = Metadata.clean(query).lowercase(Locale.ROOT)
        if (page < 1 || term.none { it.isLetterOrDigit() })
            return@coroutineScope newSearchResponseList(emptyList(), false)
        val matchesTitle = SearchListingEvidence.bdsmPornTitleMatcher(term)

        suspend fun nativeMatches(query: String): Result<SearchResponseList> =
            try {
                val result =
                    RequestLimits.required("Поиск", SEARCH_TIMEOUT_MS) { super.search(query, page) }
                // A successful search URL can still contain cards from a suggested category.
                val matches =
                    result.items.filter {
                        SearchListingEvidence.matchesBdsmListing(it.name, it.url, matchesTitle)
                    }
                Result.success(newSearchResponseList(matches, result.hasNext))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }

        val native = async {
            val alternate = if (term == "русская") async { nativeMatches("русские") } else null
            val original = nativeMatches(query)
            if (
                alternate == null || original.getOrNull()?.items.orEmpty().size >= SEARCH_BATCH_SIZE
            ) {
                alternate?.cancel()
                original
            } else {
                val answers = listOf(original, alternate.await())
                val results = answers.mapNotNull { it.getOrNull() }
                val failure = answers.firstOrNull { it.isFailure }
                if (results.none { it.items.isNotEmpty() } && failure != null) failure
                else
                    Result.success(
                        newSearchResponseList(
                            results
                                .flatMap { it.items }
                                .distinctBy { Metadata.catalogueKey(spec.id, it.url) },
                            results.any { it.hasNext },
                        )
                    )
            }
        }
        val sections = async {
            // Give the native search a head start before scanning the catalogue.
            val quick = withTimeoutOrNull(SECTION_START_DELAY_MS) { native.await().getOrNull() }
            if (quick != null && quick.items.size >= SEARCH_BATCH_SIZE) emptyMap()
            else
                searchSections(
                    spec.sections.filterNot { it.path == "/videos/trending" } + searchFeed,
                    page,
                )
        }
        val nativeResult = native.await()
        val original = nativeResult.getOrNull()
        if (original != null && original.items.size >= SEARCH_BATCH_SIZE) {
            sections.cancel()
            return@coroutineScope original
        }
        val combined =
            original?.items.orEmpty().associateByTo(linkedMapOf()) {
                Metadata.catalogueKey(spec.id, it.url)
            }
        fun addMatches(catalogues: Collection<HomePageResponse>) {
            for (listing in catalogues) for (row in listing.items) for (card in row.list) {
                if (SearchListingEvidence.matchesBdsmListing(card.name, card.url, matchesTitle)) {
                    combined.getOrPut(Metadata.catalogueKey(spec.id, card.url)) { card }
                }
            }
        }
        var catalogues = sections.await()
        addMatches(catalogues.values)
        var missingSectionPage = false
        if (page == 1)
            for (number in 2..SEARCH_SECTION_LOOKAHEAD) {
                if (combined.size >= SPARSE_SEARCH_TARGET) break
                val paged = catalogues.filterValues { it.hasNext }.keys.toList()
                if (paged.isEmpty()) break
                catalogues = searchSections(paged, number)
                missingSectionPage = missingSectionPage || catalogues.size != paged.size
                addMatches(catalogues.values)
            }
        val hasKnownSectionCursor =
            (combined.isNotEmpty() || page > 1) &&
                (missingSectionPage || catalogues.values.any { it.hasNext })
        if (combined.isEmpty() && original?.hasNext != true) nativeResult.getOrThrow()
        newSearchResponseList(
            combined.values.toList(),
            original?.hasNext == true || hasKnownSectionCursor,
        )
    }

    private suspend fun searchSections(
        sections: List<Section>,
        page: Int,
    ): Map<Section, HomePageResponse> = coroutineScope {
        sections
            .map { section -> async { searchSection(section, page)?.let { section to it } } }
            .awaitAll()
            .filterNotNull()
            .toMap()
    }

    private suspend fun searchSection(section: Section, page: Int): HomePageResponse? {
        fun cached(number: Int) =
            savedSections[section.path to number]
                ?.takeIf { System.nanoTime() - it.timestamp < CACHE_TTL_NS }
                ?.response
        return cached(page)
            ?: RequestLimits.optional(SEARCH_REQUEST_MS) {
                val request = MainPageRequest(section.name, section.path, sequentialMainPage)
                if (page in 2..SEARCH_PAGE_LIMIT && cached(page - 1) == null) {
                    // A full native result can skip the section fetch that discovers its next
                    // cursor.
                    for (number in 1 until page) {
                        val previous = cached(number) ?: liveSectionPage(number, request)
                        if (!previous.hasNext) return@optional previous.copy(items = emptyList())
                    }
                }
                liveSectionPage(page, request)
            }
    }

    private fun listingPoster(card: Element, base: String): String? {
        Metadata.poster(card, base)?.let {
            return it
        }
        val labels = "[data-poster], [data-thumbnail], [data-thumb]"
        return (sequenceOf(card) + card.select(labels).asSequence()).firstNotNullOfOrNull { element
            ->
            listOf("data-poster", "data-thumbnail", "data-thumb").firstNotNullOfOrNull {
                Metadata.imageUrl(base, element.attr(it))
            }
        }
    }

    override suspend fun page(request: PageRequest): Document {
        val localized =
            request.copy(
                headers = request.headers + ("Accept-Language" to Network.RUSSIAN_LANGUAGE)
            )
        val document = super.page(localized)
        val requested = request.url.toHttpUrl()
        val isSearch = requested.encodedPath.trimEnd('/') == "/search"
        return document.clone().apply {
            if (isSearch) {
                // The search shell includes a hidden empty-state message before JS finishes.
                select(".search-page .no-results")
                    .filter { marker ->
                        marker.hasAttr("hidden") ||
                            marker.attr("style").split(';').any { declaration ->
                                declaration
                                    .substringBefore(':')
                                    .trim()
                                    .equals("display", ignoreCase = true) &&
                                    declaration
                                        .substringAfter(':')
                                        .trim()
                                        .equals("none", ignoreCase = true)
                            }
                    }
                    .forEach { it.remove() }
                if (isSearchResult(this, request) && selectFirst(NATIVE_RESULTS) == null) {
                    SearchListingEvidence.bdsmPornSearchGrid(this)
                        ?.addClass(NATIVE_RESULTS.removePrefix("."))
                }
            }
            selectFirst(".video-header h1")?.children()?.remove()
            val publishers = setOf(requested.host, "bdsm-porn.cc", "ru.bdsm-porn.cc")
            select(".video a[href*=/video/]").forEach { link ->
                val target = link.absUrl("href").toHttpUrlOrNull()
                if (
                    target == null ||
                        target.host !in publishers ||
                        !target.encodedPath.startsWith("/video/")
                )
                    link.removeAttr("href")
            }
            for (card in select(spec.cards)) {
                if (Metadata.poster(card, baseUri()) != null) continue
                val poster = listingPoster(card, baseUri()) ?: continue
                card.selectFirst(spec.link)?.appendElement("img")?.attr("src", poster)
            }
            nextPage(this)?.let { (anchor, next) ->
                anchor.attr("rel", "next").attr("href", next.toString())
            }
        }
    }

    override fun isSearchResult(document: Document, route: PageRequest): Boolean {
        val requested = route.url.toHttpUrl()
        if (requested.encodedPath.trimEnd('/') != "/search") return true
        val actual = document.baseUri().toHttpUrlOrNull() ?: return false
        return actual.host in setOf(requested.host, "bdsm-porn.cc", "ru.bdsm-porn.cc") &&
            actual.encodedPath.trimEnd('/') == "/search" &&
            actual.queryParameter("q").equals(requested.queryParameter("q"), ignoreCase = true)
    }

    override fun nextSearchPage(
        document: Document,
        results: Element,
        route: PageRequest,
    ): PageRequest? = nextPage(document)?.second?.let { route.copy(url = it.toString()) }

    private fun nextPage(document: Document): Pair<Element, HttpUrl>? {
        val address = document.baseUri().toHttpUrl()
        val current = address.queryParameter("page")?.toIntOrNull() ?: 1
        val query = address.queryParameter("q")
        return document
            .select("a.pagenav[href], a[rel=next][href], link[rel=next][href]")
            .firstNotNullOfOrNull { anchor ->
                val next =
                    anchor.absUrl("href").toHttpUrlOrNull() ?: return@firstNotNullOfOrNull null
                if (
                    next.host != address.host ||
                        next.encodedPath.trimEnd('/') != address.encodedPath.trimEnd('/') ||
                        next.queryParameter("page")?.toIntOrNull() != current + 1
                )
                    return@firstNotNullOfOrNull null
                val outgoingQuery = next.queryParameter("q")
                if (outgoingQuery != null && outgoingQuery != query)
                    return@firstNotNullOfOrNull null
                val resolved =
                    if (query != null && outgoingQuery == null) {
                        next.newBuilder().addQueryParameter("q", query).build()
                    } else next
                anchor to resolved
            }
    }

    override fun readMetadata(document: Document): VideoDetail {
        val detail = super.readMetadata(document)
        val description =
            document.selectFirst("meta[property=og:description]")?.attr("content").orEmpty()
        val summary =
            description.takeUnless { it.startsWith("Сочное видео с тегами", ignoreCase = true) }
        val player = document.selectFirst("video#player")
        val poster = player?.let { Metadata.poster(it, document.baseUri()) }
        return detail.copy(
            poster = poster ?: detail.poster,
            description = detail.description.ifBlank { Metadata.description(summary, detail.title) },
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = coroutineScope {
        if (isOfflineCategory(data)) return@coroutineScope false
        val document = page(PageRequest(data))
        val referer = document.baseUri()
        val pageHost = referer.toHttpUrl().host
        val publisherHosts = setOf(pageHost, "bdsm-porn.cc", "ru.bdsm-porn.cc")
        val sources =
            document
                .select("video#player, video#player source")
                .asSequence()
                .flatMap { node ->
                    val type = node.attr("type").ifBlank { node.attr("data-type") }
                    sequenceOf("src", "data-src").mapNotNull { attribute ->
                        val source =
                            node.absUrl(attribute).toHttpUrlOrNull() ?: return@mapNotNull null
                        val mediaPath =
                            source.encodedPath.endsWith(".mp4", true) ||
                                source.encodedPath.endsWith(".m3u8", true)
                        val mediaType =
                            type.startsWith("video/", true) || type.contains("mpegurl", true)
                        val supported =
                            if (source.host in publisherHosts) {
                                mediaPath || mediaType || source.encodedPath.startsWith("/link_cs/")
                            } else source.isHttps && (mediaPath || mediaType)
                        if (supported) source.toString() to type else null
                    }
                }
                .distinctBy { it.first }
                .take(RELATED_LIMIT)
                .toList()

        val links =
            sources
                .map { (url, type) ->
                    async {
                        val link =
                            newExtractorLink(name, name, url, Playback.streamType(url, type)) {
                                this.referer = referer
                                headers =
                                    Network.headers(referer) +
                                        ("Accept-Language" to Network.RUSSIAN_LANGUAGE)
                            }
                        link.takeIf { Playback.checkDirectLink(it) == true }
                    }
                }
                .awaitAll()
                .filterNotNull()
        links.forEach(callback)
        links.isNotEmpty() ||
            Playback.linksFromPage(
                name,
                mainUrl,
                referer,
                document,
                emptyList(),
                subtitleCallback,
                callback,
            )
    }
}
