package com.cloudextensions.russian

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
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
import java.net.URI
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

private const val CURSOR_LIMIT = 256
private const val HISTORY_LIMIT = 256
private const val SEARCH_CACHE_SIZE = 24
private const val REDIRECT_LIMIT = 48
private const val FULL_SEARCH_MS = 1800L
private const val QUICK_SEARCH_MS = 1250L
private const val SEARCH_TTL_NS = 60_000_000_000L
private const val DEFAULT_RELATED_MS = 950L
private const val RELATED_TAGS = 3
private const val RELATED_PAGE_MS = 1_400L
private const val RELATED_CARD_LIMIT = 24
private const val RELATED_QUERIES = 3
private const val MIN_TITLE_LETTERS = 8
private const val INITIAL_RELATED_MS = 800L
private const val EXTRA_RELATED_MS = 550L

/**
 * Native Kotlin implementation shared by source profiles across all language groups. No legacy
 * provider delegation.
 */
open class RussianProvider(val spec: SiteSpec) : MainAPI(), SearchPolicy, SearchMetadataSource {
    override val preferredTitleLanguage
        get() = spec.titleLanguage

    override var name = spec.title
    override var mainUrl = spec.origin
    override var lang = "ru"
    override val supportedTypes = setOf(TvType.NSFW)
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val hasQuickSearch = false
    override val mainPage
        get() =
            spec.sections
                .filter { ContentPolicy.accepts(it.name) }
                .map { MainPageData(it.name, it.path) }

    private val homeCursors =
        Collections.synchronizedMap(BoundedMap<String, PageRequest>(CURSOR_LIMIT))
    private val homeFingerprints =
        Collections.synchronizedMap(BoundedMap<Pair<String, Int>, Set<String>>(HISTORY_LIMIT))
    private val searches =
        Collections.synchronizedMap(
            BoundedMap<Pair<String, Boolean>, SearchState>(SEARCH_CACHE_SIZE)
        )

    private class SearchState {
        val created = System.nanoTime()
        val mutex = Mutex()
        val pages = SearchPageWindow<SearchResponseList>()
        var latestPage = 0
        val seen = mutableSetOf<String>()
        val fingerprints = mutableSetOf<Set<String>>()
        var next: PageRequest? = null
    }

    private val redirects = Collections.synchronizedMap(BoundedMap<String, Section>(REDIRECT_LIMIT))

    internal fun redirectedTaxonomy(query: String): Section? = redirects[Metadata.clean(query)]

    private data class SearchPage(val cards: List<VideoCard>, val next: PageRequest?)

    protected open suspend fun page(request: PageRequest): Document {
        val document = Network.page(request, "${mainUrl.trimEnd('/')}/")
        // Follow ordinary site redirects; never replace the provider with an unrelated host.
        val actual = URI(document.baseUri())
        val host = actual.host.orEmpty()
        if (
            spec.id == "Huyamba" &&
                Regex("(?i)(?:^|\\.)huyamba\\.(?:name|mobi)$").containsMatchIn(host)
        )
            mainUrl = "${actual.scheme}://$host"
        if (spec.id == "Ebalka" && host.matches(Regex("\\d*ebalka\\.ru\\.actor")))
            mainUrl = "${actual.scheme}://$host"
        return document
    }

    protected fun response(card: VideoCard): SearchResponse =
        newMovieSearchResponse(card.title, card.url, TvType.NSFW) {
            posterUrl = card.poster
            posterHeaders = Network.headers("${mainUrl.trimEnd('/')}/")
        }

    protected fun listingTags(url: String): List<String> = Metadata.cardTags(url)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        require(page >= 1)
        val key = "${request.data}:$page"
        val route =
            if (page == 1)
                PageRequest(
                    absolute(mainUrl, request.data)
                        ?: throw ErrorLoadingException("Некорректный адрес раздела")
                )
            else
                homeCursors[key]
                    ?: return newHomePageResponse(
                        HomePageList(request.name, emptyList(), true),
                        false,
                    )
        val document = page(route)
        val cards = Metadata.cards(document, spec)
        val deduplicatePages = spec.id in setOf("TubeBDSM", "HcBDSMX", "Pervertium")
        val keys = cards.map { Metadata.catalogueKeys(spec.id, it.url) }
        val fingerprint = keys.flatten().toSet()
        val (repeats, earlierCards) =
            synchronized(homeFingerprints) {
                val previous = homeFingerprints[request.data to (page - 1)]
                val earlier =
                    if (deduplicatePages && page > 1) {
                        homeFingerprints.entries
                            .asSequence()
                            .filter { (key, _) -> key.first == request.data && key.second < page }
                            .flatMap { it.value.asSequence() }
                            .toSet()
                    } else emptySet()
                if (deduplicatePages && page == 1)
                    homeFingerprints.keys.removeAll { it.first == request.data }
                homeFingerprints[request.data to page] = fingerprint
                (page > 1 && fingerprint.isNotEmpty() && fingerprint == previous) to earlier
            }
        val next =
            if (repeats) null else Pagination.next(document, route)?.takeUnless { it == route }
        if (next != null) homeCursors["${request.data}:${page+1}"] = next
        else homeCursors.remove("${request.data}:${page+1}")
        val fresh =
            if (repeats) emptyList()
            else if (earlierCards.isEmpty()) cards
            else cards.filterIndexed { index, _ -> keys[index].none(earlierCards::contains) }
        return newHomePageResponse(
            HomePageList(request.name, fresh.map(::response), true),
            next != null,
        )
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query, 1).items

    // This provider follows one upstream query. ReliableProvider merges the original and translated
    // queries.
    override suspend fun search(query: String, page: Int): SearchResponseList =
        searchPages(Metadata.clean(query), page)

    internal suspend fun taxonomySearch(section: Section, page: Int): SearchResponseList {
        val url =
            absolute(mainUrl, section.path) ?: return newSearchResponseList(emptyList(), false)
        return searchPages("taxonomy:$url", page, url)
    }

    internal suspend fun taxonomyLinks(
        terms: Set<String>,
        allMatches: Boolean = false,
    ): List<Section> {
        val root = page(PageRequest(mainUrl.trimEnd('/') + "/"))
        val links = TaxonomySearch.links(root, terms, expandGenre = allMatches)
        val published = coroutineScope {
            TaxonomySearch.directories(root, includeCategories = true)
                .map { directory ->
                    async {
                        RequestLimits.optional(
                                if (allMatches) FULL_SEARCH_MS else QUICK_SEARCH_MS
                            ) {
                                TaxonomySearch.links(
                                    page(PageRequest(directory)),
                                    terms,
                                    expandGenre = allMatches,
                                )
                            }
                            .orEmpty()
                    }
                }
                .awaitAll()
                .flatten()
        }
        return links + published
    }

    private suspend fun searchPages(
        term: String,
        page: Int,
        taxonomyUrl: String? = null,
    ): SearchResponseList {
        if (term.isEmpty() || page < 1) return newSearchResponseList(emptyList(), false)
        val searchKey = term to ContentPolicy.enabled
        val state =
            synchronized(searches) {
                val cached = searches[searchKey]
                if (
                    cached == null ||
                        page == 1 && System.nanoTime() - cached.created > SEARCH_TTL_NS
                ) {
                    SearchState().also { searches[searchKey] = it }
                } else cached
            }
        return state.mutex.withLock {
            state.pages[page]?.let {
                return@withLock it
            }
            // An evicted page can be replayed without rewinding the active source cursor.
            val progress = if (page <= state.latestPage) SearchState() else state
            for (number in (progress.latestPage + 1)..page) {
                val route =
                    if (number == 1) taxonomyUrl?.let { PageRequest(it) } ?: searchRequest(term)
                    else progress.next
                if (route == null) return@withLock newSearchResponseList(emptyList(), false)
                val result =
                    fetchSearchPage(
                        route,
                        taxonomyUrl != null,
                        term.takeIf { number == 1 && taxonomyUrl == null },
                    )
                val fingerprint =
                    result.cards.flatMap { Metadata.catalogueKeys(spec.id, it.url) }.toSet()
                val repeats = fingerprint.isNotEmpty() && !progress.fingerprints.add(fingerprint)
                progress.next = result.next.takeUnless { repeats }
                val fresh =
                    if (repeats) emptyList()
                    else
                        result.cards.filter { card ->
                            val keys = Metadata.catalogueKeys(spec.id, card.url)
                            val duplicate = keys.any(progress.seen::contains)
                            progress.seen.addAll(keys)
                            !duplicate
                        }
                progress.pages[number] =
                    newSearchResponseList(fresh.map(::response), progress.next != null)
                progress.latestPage = number
            }
            checkNotNull(progress.pages[page])
        }
    }

    protected open suspend fun searchRequest(term: String): PageRequest {
        Pagination.pathSearch(spec, mainUrl, term)?.let {
            return it
        }
        val root = page(PageRequest(mainUrl.trimEnd('/') + "/"))
        return Pagination.search(root, spec, mainUrl, term)
    }

    protected open fun isSearchResult(document: Document, route: PageRequest): Boolean = true

    protected open fun nextSearchPage(
        document: Document,
        results: Element,
        route: PageRequest,
    ): PageRequest? = Pagination.next(results, route)

    protected open fun acceptsCategoryRedirect(route: PageRequest, document: Document): Boolean =
        false

    protected open fun reuseCategoryRedirect(route: PageRequest, document: Document): Boolean =
        false

    private suspend fun fetchSearchPage(
        route: PageRequest,
        taxonomy: Boolean = false,
        term: String? = null,
    ): SearchPage {
        val document = page(route.copy(allowNotFound = true))
        val actual = URI(document.baseUri())
        if (!taxonomy && term != null) {
            redirects.remove(term)
            val requested = URI(route.url)
            val path = actual.path.orEmpty()
            val aliases = Translation.searchAliases(term)
            val terms = (listOf(term) + aliases).flatMap(TaxonomySearch::terms).toSet()
            if (
                requested.host?.removePrefix("www.") == actual.host?.removePrefix("www.") &&
                    path.trimEnd('/') != requested.path.orEmpty().trimEnd('/') &&
                    (TaxonomySearch.matchesPath(path, terms, expandGenre = aliases.isNotEmpty()) ||
                        acceptsCategoryRedirect(route, document)) &&
                    document.selectFirst(spec.cards) != null
            ) {
                if (!reuseCategoryRedirect(route, document)) {
                    redirects[term] = Section(term, document.baseUri())
                    return SearchPage(emptyList(), null)
                }
            }
        }
        if (taxonomy) {
            val path = actual.path.orEmpty().trim('/')
            val requested = URI(route.url).path.orEmpty().trim('/')
            val fallback =
                path.substringAfterLast('/') in setOf("popular", "trending", "latest", "new")
            if (
                document.attr("data-response-code") in setOf("404", "410") ||
                    path.isEmpty() ||
                    fallback && path != requested
            )
                return SearchPage(emptyList(), null)
        } else if (Metadata.emptySearch(document, route) || !isSearchResult(document, route)) {
            return SearchPage(emptyList(), null)
        }
        val results =
            if (!taxonomy && spec.searchContainer.isNotBlank()) {
                document.selectFirst(spec.searchContainer) ?: return SearchPage(emptyList(), null)
            } else {
                document
            }
        val cards =
            if (taxonomy) Metadata.cards(results, spec)
            else Metadata.searchCards(results, spec, empty = false)
        val next =
            (if (taxonomy) Pagination.next(results, route)
                else nextSearchPage(document, results, route))
                ?.takeUnless { it == route }
        return SearchPage(cards, next)
    }

    override suspend fun fullTitle(url: String): String =
        searchMetadata(url, includeOriginal = false).title

    protected open fun readMetadata(document: Document): VideoDetail =
        Metadata.detail(document, spec)

    protected open suspend fun reviewMetadata(
        document: Document,
        detail: VideoDetail,
    ): VideoDetail = detail

    protected open suspend fun reviewHomeMetadata(
        document: Document,
        detail: VideoDetail,
    ): VideoDetail = reviewMetadata(document, detail)

    final override suspend fun searchMetadata(url: String): VideoDetail =
        searchMetadata(url, includeOriginal = true)

    internal suspend fun homeMetadata(url: String): VideoDetail =
        searchMetadata(url, includeOriginal = true, home = true)

    private suspend fun searchMetadata(
        url: String,
        includeOriginal: Boolean,
        home: Boolean = false,
    ): VideoDetail {
        val document =
            page(
                PageRequest(
                    url,
                    allowNotFound = if (home) requiresListingReview else requiresSearchReview,
                )
            )
        if (document.attr("data-response-code") in setOf("404", "410")) {
            throw ErrorLoadingException("Видео удалено или недоступно")
        }
        if (spec.id == "ThisVid" && document.selectFirst(".box ul.description") == null)
            throw ErrorLoadingException("Не удалось проверить категории ThisVid")
        val base = readMetadata(document)
        val meta =
            when {
                home -> reviewHomeMetadata(document, base)
                includeOriginal -> reviewMetadata(document, base)
                else -> base
            }
        val heading = document.selectFirst("h1")?.text().orEmpty()
        if (
            !ContentPolicy.accepts(
                heading,
                meta.tags + Metadata.cardTags(url),
                meta.description,
                spec.id,
            )
        )
            throw ErrorLoadingException("Видео скрыто фильтром категорий")
        if (meta.title.isBlank()) throw ErrorLoadingException("Название не получено")
        return meta
    }

    protected open val relatedBudgetMillis = DEFAULT_RELATED_MS

    protected open suspend fun enrichMetadata(
        document: Document,
        detail: VideoDetail,
    ): VideoDetail = detail

    override suspend fun load(url: String): LoadResponse = loadDocument(url, page(PageRequest(url)))

    protected suspend fun loadDocument(url: String, document: Document): LoadResponse {
        val detail = enrichMetadata(document, readMetadata(document))
        if (detail.title.isBlank()) throw ErrorLoadingException("На странице нет названия видео")
        if (
            !ContentPolicy.accepts(
                detail.title,
                detail.tags + Metadata.cardTags(url),
                detail.description,
                spec.id,
            )
        )
            throw ErrorLoadingException("Видео скрыто фильтром категорий")
        val posterHeaders = Network.imageHeaders(detail.poster, mainUrl.trimEnd('/') + "/")
        if (this !is PosterSource) ImagePrefetch.warm(detail.poster, posterHeaders)
        val recommendations =
            RequestLimits.optional(relatedBudgetMillis) { related(document, detail, url) }.orEmpty()
        return newMovieLoadResponse(detail.title, url, TvType.NSFW, url) {
            posterUrl = detail.poster
            this.posterHeaders = posterHeaders
            plot = Metadata.plot(detail)
            tags = detail.tags
            year = detail.year
            this.recommendations = recommendations
            // No rounded minute value is reused as an exact duration.
            applyVideoDuration(detail.duration)
        }
    }

    internal suspend fun relatedForSearch(url: String): List<SearchResponse> {
        val document = page(PageRequest(url))
        val detail = readMetadata(document)
        if (
            !ContentPolicy.accepts(
                detail.title,
                detail.tags + Metadata.cardTags(url),
                detail.description,
                spec.id,
            )
        ) {
            return emptyList()
        }
        return related(document, detail, url)
    }

    protected open fun nativeRelatedCards(document: Document): List<VideoCard> =
        document.select(spec.related).flatMap { Metadata.cards(it, spec) }

    protected open fun relatedCategoryUrls(document: Document): List<String> = emptyList()

    protected fun publishedRelatedCategories(document: Document): List<String> =
        document
            .select(spec.tagSelector)
            .filter { ContentPolicy.accepts(it.text(), source = spec.id) }
            .map { it.absUrl("href") }

    protected open suspend fun related(
        document: Document,
        detail: VideoDetail,
        url: String,
    ): List<SearchResponse> {
        val result = LinkedHashMap<String, VideoCard>()
        fun add(cards: List<VideoCard>) {
            for (card in cards) if (
                Metadata.catalogueKey(spec.id, card.url) != Metadata.catalogueKey(spec.id, url)
            )
                result.putIfAbsent(Metadata.catalogueKey(spec.id, card.url), card)
        }
        add(nativeRelatedCards(document))
        if (result.isEmpty()) {
            val endpoint =
                document.selectFirst("#related-videos[hx-get]")?.attr("hx-get")?.let {
                    absolute(document.baseUri(), it)
                }
            if (endpoint != null && URI(endpoint).host == URI(document.baseUri()).host) {
                try {
                    add(Metadata.cards(page(PageRequest(endpoint)), spec))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {}
            }
        }
        val categoryTarget = if (spec.id == "Ebalka") RELATED_CARD_LIMIT else RECOMMENDATION_LIMIT
        if (result.size < categoryTarget) {
            val origin = document.baseUri().toHttpUrlOrNull()
            val categories =
                relatedCategoryUrls(document)
                    .asSequence()
                    .mapNotNull { it.toHttpUrlOrNull() }
                    .filter { it.host == origin?.host && it.encodedPath != "/" }
                    .distinct()
                    .take(RELATED_TAGS)
                    .toList()
            val batches = coroutineScope {
                categories
                    .map { category ->
                        async {
                            RequestLimits.optional(RELATED_PAGE_MS) {
                                    val listing =
                                        Network.catalogue { page(PageRequest(category.toString())) }
                                    val address = listing.baseUri().toHttpUrlOrNull()
                                    if (
                                        address?.host != category.host ||
                                            address.encodedPath.trimEnd('/') !=
                                                category.encodedPath.trimEnd('/')
                                    ) {
                                        return@optional emptyList()
                                    }
                                    Metadata.cards(listing, spec).take(RELATED_CARD_LIMIT)
                                }
                                .orEmpty()
                        }
                    }
                    .awaitAll()
            }
            batches.forEach(::add)
        }
        if (result.size < RECOMMENDATION_LIMIT) {
            val count = if (spec.id in recommendFromSearch) RELATED_QUERIES else 1
            val terms =
                detail.tags
                    .filter { ContentPolicy.accepts(it) }
                    .distinctBy(String::lowercase)
                    .take(count)
                    .ifEmpty {
                        listOf(detail.title).filter {
                            result.isEmpty() &&
                                count > 1 &&
                                it.count(Char::isLetter) >= MIN_TITLE_LETTERS &&
                                ContentPolicy.accepts(it)
                        }
                    }
            val budget = if (result.isEmpty()) INITIAL_RELATED_MS else EXTRA_RELATED_MS
            val batches =
                RequestLimits.optional(budget) {
                        coroutineScope {
                            terms
                                .map { term ->
                                    async {
                                        RequestLimits.optional(budget) {
                                                fetchSearchPage(searchRequest(term)).cards
                                            }
                                            .orEmpty()
                                    }
                                }
                                .awaitAll()
                        }
                    }
                    .orEmpty()
            batches.forEach(::add)
        }
        return result.values.map(::response)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = Playback.links(name, mainUrl, data, subtitleCallback, callback)
}
