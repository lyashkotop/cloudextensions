package com.cloudextensions.russian

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import okhttp3.Interceptor
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val DETAIL_MAX_AGE_NANOS = 75_000_000_000L
private const val SEARCH_REVIEW_LIMIT = 7
private const val SEARCH_PAGE_MINIMUM = 4
private const val BDSMPORN_FIRST_PAGE_MINIMUM = 8
private const val BDSMPORN_FIRST_PAGE_REVIEW_TARGET = 12
private const val SEARCH_PAGE_SIZE = 20
private const val SEARCH_POSTER_COUNT = 3
private const val MAX_UPSTREAM_PAGES_PER_EXPANSION = 4
private const val SEARCH_REVIEW_BUDGET_MS = 1_600L
private const val REQUIRED_SEARCH_REVIEW_BUDGET_MS = 6_000L
private const val BDSM_SPARSE_SEARCH_BUDGET_MS = 4_400L
private const val LISTING_TIMEOUT_MS = 22_000L
private val slowFirstPageSources = setOf(
    "Vpoisk", "BoundHub", "ThisVid", "HcBDSMX", "XRares", "PornoRussia",
    "SickR", "Huyamba", "ProstoPorno", "Strip2", "Semyana",
    "RoughXXXTube", "XHamster", "NoodleMagazine", "TubeBDSM",
)
private const val FIRST_PAGE_TARGET_MS = 3_000L
private const val FIRST_PAGE_MERGE_MS = 1_700L
private val uniqueResolutions = setOf("Beeg", "EPorner", "TubeBDSM")
private val tracksRemovedVideos = setOf("HcBDSMX", "HurtSex", "PornVideos", "TubeSafari")
private const val HOME_LOOKAHEAD_MS = 600L
private const val PRIMARY_HOME_TIMEOUT_MS = 19_000L
private const val HOME_SNAPSHOT_MAX_AGE_NANOS = 180_000_000_000L
private val homeAccessError = Regex("(?iu)\\b(?:401|403|429)\\b|cloudflare|ограничил доступ|нужен вход|access restricted")
private const val RECOMMENDATION_REVIEW_MS = 450L
private val cardPrefetchSlots = Semaphore(2)

/** UI request bounds and one real preview shared by the search and detail response. */
class ReliableProvider(
    private val source: MainAPI,
    private val providerId: String? = (source as? RussianProvider)?.spec?.id,
): MainAPI() {
    override var name:String get()=source.name;set(value){source.name=value}
    override var mainUrl:String get()=source.mainUrl;set(value){source.mainUrl=value}
    override var lang:String get()=source.lang;set(value){source.lang=value}
    override val supportedTypes get()=source.supportedTypes
    override val hasMainPage get() = source.hasMainPage && mainPage.isNotEmpty()
    override val mainPage get()=source.mainPage
    override val hasQuickSearch get()=source.hasQuickSearch
    override val hasDownloadSupport get()=source.hasDownloadSupport
    override val hasChromecastSupport get()=source.hasChromecastSupport
    override val vpnStatus get()=source.vpnStatus
    private val titleLanguage get() = (source as? SearchPolicy)?.preferredTitleLanguage.orEmpty()
    private val titlePermits = Semaphore(4)
    private val requiresListingReview get() = (source as? SearchPolicy)?.requiresListingReview == true ||
        (source as? AdaptedProvider)?.requiresListingReview == true
    private val searchMetadataSource get() = source as? SearchMetadataSource ?: (source as? AdaptedProvider)?.searchMetadataSource

    private fun accepts(title: String, tags: List<String>, description: String? = null) =
        ContentPolicy.accepts(title, tags, description, providerId)
    private val removedVideos = java.util.Collections.synchronizedMap(BoundedMap<String, Long>(128))

    private fun isAvailable(url: String): Boolean {
        val removedAt = removedVideos[videoKey(url)] ?: return true
        return System.nanoTime() - removedAt >= 300_000_000_000L
    }

    private fun isListable(url: String): Boolean = isAvailable(url) && savedReview(url)?.allowed != false

    private fun normalizeCard(
        card: SearchResponse,
        image: String? = card.posterUrl?.takeIf { it.startsWith("file:") }
            ?: Metadata.rememberPoster(card.url, card.posterUrl),
        title: String = Metadata.title(card.url, listOf(card.name), language = titleLanguage),
    ): SearchResponse {
        if (card !is MovieSearchResponse) return card
        val headers = if (image?.startsWith("file:") == true) emptyMap()
        else Network.imageHeaders(image, mainUrl.trimEnd('/') + "/") + card.posterHeaders.orEmpty()
        return card.copy(name = title, posterUrl = image, posterHeaders = headers)
    }

    private suspend fun expandTitle(card: SearchResponse, deadline: Long): String? = titlePermits.withPermit {
        val budget = minOf(2500L, ((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(1))
        RequestLimits.optional(budget) {
            if (source is SearchPolicy) source.fullTitle(card.url) else {
                val page = Network.page(PageRequest(card.url), mainUrl)
                Metadata.detail(page, SiteSpec("title", name, mainUrl, ".none", "a", "h1", emptyList())).title
            }
        }?.takeIf { it.isNotBlank() }
    }

    private suspend fun cards(
        items: List<SearchResponse>, expandTitles: Boolean = true, warmPosters: Boolean = true,
    ): List<SearchResponse> = coroutineScope {
        val deadline = System.nanoTime() + 3_000_000_000L
        val allowed = items.filter { isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url)) }
        val posters = allowed.map { card -> normalizeCard(card, title = card.name) }
        if (warmPosters) ImagePrefetch.warm(posters, priority = true)
        val titles = allowed.map { card ->
            if (expandTitles && Metadata.isTruncatedTitle(card.name)) async { expandTitle(card, deadline) } else null
        }
        posters.mapIndexedNotNull { index, card ->
            val expanded = titles[index]?.await()
            val title = Metadata.title(card.url, listOf(expanded ?: card.name), language = titleLanguage, fromDetail = expanded != null)
            if (!accepts(title, Metadata.cardTags(card.url))) return@mapIndexedNotNull null
            if (card is MovieSearchResponse && title != card.name) card.copy(name = title) else card
        }
    }
    private val posterPermits = Semaphore(12)
    private data class PosterKey(val video: String, val poster: String?, val headers: Map<String, String>)
    private val resolvedPosters = java.util.Collections.synchronizedMap(BoundedMap<PosterKey, Pair<Long, String>>(256))

    private fun cachedPoster(key: PosterKey): String? = resolvedPosters[key]?.takeIf {
        System.nanoTime() - it.first < 90_000_000_000L &&
            (!it.second.startsWith("file:") || runCatching { File(URI(it.second)).isFile }.getOrDefault(false))
    }?.second

    private suspend fun resolvePoster(
        provider: PosterSource, url: String, poster: String?, headers: Map<String, String>,
        home: Boolean = false, timeoutMs: Long = provider.posterTimeoutMs,
    ): String? {
        val key = PosterKey(videoKey(url), poster, headers.toMap())
        cachedPoster(key)?.let { return it }
        val resolved = RequestLimits.optional(timeoutMs) {
            posterPermits.withPermit {
                if (home) provider.resolveHomePoster(url, poster, headers) else provider.resolvePoster(url, poster, headers)
            }
        }
        if (resolved != null && resolved != poster) resolvedPosters[key] = System.nanoTime() to resolved
        return resolved
    }

    private val queuedHomePosters = ConcurrentHashMap.newKeySet<String>()
    private val detailPrefetch = CoroutineScope(SupervisorJob() + Dispatchers.IO + Network.Background)
    private val pendingHomePosters by lazy {
        Channel<MovieSearchResponse>(48).also { queue ->
            repeat(2) {
                detailPrefetch.launch {
                    val provider = source as? PosterSource ?: return@launch
                    for (card in queue) {
                        try {
                            val headers = card.posterHeaders.orEmpty()
                            val poster = resolvePoster(provider, card.url, card.posterUrl, headers)
                            if (poster != null && poster != card.posterUrl) {
                                Metadata.rememberPoster(card.url, poster)
                                ImagePrefetch.warm(poster, resolvedPosterHeaders(poster, card.url, headers))
                            }
                        } catch (_: LinkageError) {
                        } finally {
                            queuedHomePosters.remove(videoKey(card.url))
                        }
                    }
                }
            }
        }
    }

    private fun queueHomePoster(card: MovieSearchResponse) {
        if (source !is NoodlePosterSource) return
        queuePoster(card)
    }

    private fun queuePoster(card: MovieSearchResponse) {
        val key = videoKey(card.url)
        if (queuedHomePosters.add(key) && pendingHomePosters.trySend(card).isFailure) {
            queuedHomePosters.remove(key)
        }
    }

    private fun resolvedPosterHeaders(poster: String, url: String, headers: Map<String, String>): Map<String, String> =
        if (poster.startsWith("file:")) emptyMap() else Network.replacementImageHeaders(poster, url, headers)

    private fun fastHomeCards(items: List<SearchResponse>): List<SearchResponse> = items.mapIndexed { index, card ->
        if (card !is MovieSearchResponse) return@mapIndexed card
        val headers = card.posterHeaders.orEmpty()
        val original = card.posterUrl
        val resolved = cachedPoster(PosterKey(videoKey(card.url), original, headers))
        if (resolved != null && resolved != original) {
            card.copy(posterUrl = resolved, posterHeaders = resolvedPosterHeaders(resolved, card.url, headers))
        } else {
            if (original.isNullOrBlank() || (index < 3 && !PosterRequests.confirmed(original, headers)) ||
                PosterRequests.knownUnavailable(original, headers)
            ) {
                queueHomePoster(card)
            }
            card
        }
    }

    private suspend fun repairSearchPoster(card: MovieSearchResponse): MovieSearchResponse {
        val provider = source as? PosterSource ?: return SearchPosters.repairFromDetail(card)
        val headers = card.posterHeaders.orEmpty()
        val poster = resolvePoster(provider, card.url, card.posterUrl, headers)
        if (poster == null || poster == card.posterUrl) return SearchPosters.repairFromDetail(card)
        Metadata.rememberPoster(card.url, poster)
        return card.copy(posterUrl = poster, posterHeaders = resolvedPosterHeaders(poster, card.url, headers))
    }

    private fun cachedSearchPoster(item: SearchResponse): SearchResponse {
        if (source !is NoodlePosterSource || item !is MovieSearchResponse) return item
        val headers = item.posterHeaders.orEmpty()
        val image = cachedPoster(PosterKey(videoKey(item.url), item.posterUrl, headers))
            ?: StoryboardPosters.cached(item.url) ?: return item
        return item.copy(posterUrl = image, posterHeaders = resolvedPosterHeaders(image, item.url, headers))
    }

    private suspend fun withResolvedPosters(
        items: List<SearchResponse>, missingOnly: Boolean = false, home: Boolean = false,
    ): List<SearchResponse> = coroutineScope {
        val provider = source as? PosterSource ?: return@coroutineScope items
        items.mapIndexed { index, item -> async {
            if (item !is MovieSearchResponse || (missingOnly && !item.posterUrl.isNullOrBlank())) return@async item
            val headers = item.posterHeaders.orEmpty()
            val original = item.posterUrl
            val poster = if (provider.reuseConfirmedPosters && original != null && PosterRequests.confirmed(original, headers)) {
                original
            } else {
                resolvePoster(provider, item.url, original, headers, home)
            }
            val ready = if (poster == null || poster == item.posterUrl) item else {
                Metadata.rememberPoster(item.url, poster)
                item.copy(posterUrl = poster, posterHeaders = resolvedPosterHeaders(poster, item.url, headers))
            }
            if (index < 3) ImagePrefetch.warm(listOf(ready), priority = true)
            ready
        } }.awaitAll()
    }
    private data class Review(val allowed:Boolean,val detail:LoadResponse?,val title:String?=detail?.name)
    private val reviews=java.util.Collections.synchronizedMap(BoundedMap<CardKey,Pair<Long,Review>>(128))
    private val homeReviews=java.util.Collections.synchronizedMap(BoundedMap<CardKey,Pair<Long,Review>>(128))
    private val reviewPermits = Semaphore(6)
    private val homeReviewPermits = if (providerId == "PornoRussia") Semaphore(10) else reviewPermits
    private fun savedReview(url: String, maxAgeNanos: Long = 300_000_000_000L): Review? =
        savedReview(CardKey(videoKey(url), ContentPolicy.enabled), maxAgeNanos)

    private fun savedReview(key: CardKey, maxAgeNanos: Long): Review? =
        reviews[key]?.takeIf { System.nanoTime() - it.first < maxAgeNanos }?.second
    private fun remainingMillis(deadline: Long) = (deadline - System.nanoTime()) / 1_000_000

    private suspend fun review(
        card: SearchResponse, deadline: Long, maxAgeNanos: Long = 300_000_000_000L, home: Boolean = false,
    ): Review? {
        val key = CardKey(videoKey(card.url), ContentPolicy.enabled)
        fun cached() = savedReview(key, maxAgeNanos) ?: if (home) {
            homeReviews[key]?.takeIf { System.nanoTime() - it.first < maxAgeNanos }?.second
        } else null
        cached()?.let { return it }
        val result = RequestLimits.optional(remainingMillis(deadline)) {
            (if (home) homeReviewPermits else reviewPermits).withPermit {
                cached()?.let { return@withPermit it }
                val budget = minOf(3500L, remainingMillis(deadline))
                RequestLimits.optional(budget) {
                    try {
                        val reader = searchMetadataSource
                        if (reader != null) {
                            val meta = if (home && reader is RussianProvider) reader.homeMetadata(card.url)
                                else reader.searchMetadata(card.url)
                            Review(accepts(meta.title, meta.tags + Metadata.cardTags(card.url), meta.description), null, meta.title)
                        } else {
                            val detail = withContext(CardRecommendations(detailPrefetch, recommendationFetchPermits)) {
                                source.load(card.url)
                            } ?: return@optional null
                            Review(accepts(detail.name, detail.tags.orEmpty() + Metadata.cardTags(card.url), detail.plot), detail)
                        }
                    } catch (e: ErrorLoadingException) {
                        if (excludedDetails.containsMatchIn(e.message.orEmpty())) Review(false, null) else null
                    }
                }
            }
        }?.takeIf { key.filtered == ContentPolicy.enabled } ?: return null
        // A homepage check can approve local metadata when its partner does not answer.
        val cache = if (home && result.allowed) homeReviews else reviews
        cache[key] = System.nanoTime() to result
        return result
    }

    private val excludedDetails = Regex("(?iu)hidden by category filter|скрыто фильтром|приватн|private video|видео удалено или недоступно")

    private suspend fun reviewedCards(
        items: List<SearchResponse>, deadline: Long, early: Map<String, Deferred<Review?>> = emptyMap(),
        returnAfter: Int = Int.MAX_VALUE, home: Boolean = false,
    ): List<SearchResponse> = coroutineScope {
        suspend fun checked(card: SearchResponse): SearchResponse? {
            val prechecked = early[videoKey(card.url)]?.let { task ->
                RequestLimits.optional(remainingMillis(deadline)) { task.await() }
            }
            val approved = (prechecked ?: review(card, deadline, home = home))?.takeIf { it.allowed } ?: return null
            val full = approved.title?.let {
                Metadata.title(card.url, listOf(it), language = titleLanguage, fromDetail = true)
            } ?: card.name
            return if (card is MovieSearchResponse) card.copy(name = full) else card
        }

        if (items.size <= returnAfter) return@coroutineScope items.map { card ->
            async { checked(card) }
        }.awaitAll().filterNotNull()

        val completed = Channel<Pair<Int, SearchResponse?>>(items.size)
        val checks = items.mapIndexed { index, card -> launch { completed.send(index to checked(card)) } }
        val accepted = sortedMapOf<Int, SearchResponse>()
        var remaining = items.size
        suspend fun collect() {
            val (index, card) = completed.receive()
            if (card != null) accepted[index] = card
            remaining--
        }
        try {
            while (remaining > 0 && accepted.size < returnAfter) collect()
            withTimeoutOrNull(300) { while (remaining > 0) collect() }
            accepted.values.toList()
        } finally {
            checks.forEach { it.cancel() }
        }
    }

    private suspend fun prepareSearch(
        items: List<SearchResponse>, deadline: Long, reviewRank: Map<String, Int>, early: Map<String, Deferred<Review?>>,
        firstPage: Boolean, mustReview: Boolean,
    ): List<SearchResponse> = coroutineScope {
        val normalized = items.filter { isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url)) }.map { normalizeCard(it) }
        ImagePrefetch.warm(normalized, priority = true)
        val reviewed = withContext(Network.CacheDetail) {
            if (!mustReview) normalized
            else {
                // Share detail checks across languages and return the verified cards in site order.
                val queue = if (reviewRank.isEmpty()) normalized else normalized.sortedBy { reviewRank[searchKey(it)] ?: Int.MAX_VALUE }
                val target = when {
                    !firstPage || providerId == null -> Int.MAX_VALUE
                    providerId == "BdsmPorn" -> BDSMPORN_FIRST_PAGE_REVIEW_TARGET
                    providerId == "XHamster" || providerId == "TubeBDSM" -> SEARCH_POSTER_COUNT
                    else -> 6
                }
                val accepted = reviewedCards(queue, deadline, early, returnAfter = target).associateBy(::searchKey)
                normalized.mapNotNull { accepted[searchKey(it)] }
            }
        }
        reviewed.map { card ->
            async {
                if (card !is MovieSearchResponse || !Metadata.isTruncatedTitle(card.name)) return@async card
                val title = RequestLimits.optional(remainingMillis(deadline)) { expandTitle(card, deadline) }
                if (title == null) card
                else if (!accepts(title, Metadata.cardTags(card.url))) null
                else card.copy(name = Metadata.title(card.url, listOf(title), language = titleLanguage, fromDetail = true))
            }
        }.awaitAll().filterNotNull()
    }
    private val randomHome = RandomHome(::searchKey)
    private data class HomeSnapshot(val request: MainPageRequest, val filtered: Boolean, val rows: List<HomePageList>, val savedAt: Long)
    @Volatile private var primaryHome: HomeSnapshot? = null
    @Volatile private var backupHome: HomeSnapshot? = null

    override suspend fun getMainPage(page:Int,request:MainPageRequest):HomePageResponse = RequestLimits.required("Главная", LISTING_TIMEOUT_MS) {
        val deadline = System.nanoTime() + LISTING_TIMEOUT_MS * 1_000_000L
        val sections = mainPage
        val first = sections.firstOrNull()
        val primary = page == 1 && first != null && first.name == request.name && first.data == request.data
        val reviewDeadline = deadline - 6_000_000_000L
        val filtered = ContentPolicy.enabled
        if (!primary) {
            val result = loadHome(page, request, reviewDeadline)
            if (result.items.isEmpty()) return@required newHomePageResponse(emptyList(), false)
            if (page == 1 && filtered == ContentPolicy.enabled) backupHome = HomeSnapshot(request, filtered, result.items, System.nanoTime())
            return@required result
        }

        var failure: Exception? = null
        val result = try {
            withTimeoutOrNull(PRIMARY_HOME_TIMEOUT_MS) { loadHome(page, request, reviewDeadline) }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            if (homeAccessError.containsMatchIn(error.message.orEmpty())) throw error
            failure = error
            null
        }
        if (result != null && result.items.isNotEmpty()) {
            if (filtered == ContentPolicy.enabled) primaryHome = HomeSnapshot(request, filtered, result.items, System.nanoTime())
            return@required result
        }

        cachedHome(primaryHome?.takeIf { it.request == request })?.let { return@required it }

        val alternatives = buildList {
            if (result?.hasNext == true) add(2 to request)
            for (section in sections.drop(1).distinctBy { it.data }) {
                if (section.data != request.data) add(1 to MainPageRequest(section.name, section.data, section.horizontalImages))
            }
        }.take(2)
        val fallback = fallbackHome(alternatives, deadline)
        if (fallback != null) return@required fallback
        val backup = backupHome?.takeIf { saved ->
            sections.any { it.data == saved.request.data && it.name == saved.request.name }
        }
        cachedHome(backup)?.let { return@required it }
        if (failure != null) throw failure
        throw ErrorLoadingException(if (result == null) "Главная: источник не ответил вовремя. Повтори запрос."
            else "Главная: источник не вернул доступных карточек")
    }

    private fun cachedHome(snapshot: HomeSnapshot?): HomePageResponse? {
        if (snapshot == null || snapshot.filtered != ContentPolicy.enabled ||
            System.nanoTime() - snapshot.savedAt >= HOME_SNAPSHOT_MAX_AGE_NANOS) return null
        val rows = snapshot.rows.map { row ->
            row.copy(list = row.list.filter { isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url)) })
        }.filter { it.list.isNotEmpty() }
        return rows.takeIf { it.isNotEmpty() }?.let { newHomePageResponse(it, false) }
    }

    private suspend fun fallbackHome(alternatives: List<Pair<Int, MainPageRequest>>, deadline: Long): HomePageResponse? = coroutineScope {
        val budget = minOf(5_000L, remainingMillis(deadline) - 250L)
        if (alternatives.isEmpty() || budget <= 0L) return@coroutineScope null
        val reviewDeadline = System.nanoTime() + maxOf(1L, budget - 200L) * 1_000_000L
        val results = Channel<HomePageResponse?>(alternatives.size)
        val attempts = alternatives.map { (page, request) ->
            launch {
                results.send(RequestLimits.optional(budget) { loadHome(page, request, reviewDeadline, preview = true) })
            }
        }
        try {
            repeat(attempts.size) {
                val result = results.receive() ?: return@repeat
                if (result.items.isNotEmpty()) return@coroutineScope newHomePageResponse(result.items, false)
            }
            null
        } finally {
            attempts.forEach { it.cancel() }
        }
    }

    private suspend fun loadHome(page: Int, request: MainPageRequest, reviewDeadline: Long, preview: Boolean = false): HomePageResponse {
        val fastHome = (source as? NoodlePosterSource)?.fastHomeCovers == true
        val fastReview = providerId == "TubeSafari" || providerId == "HurtSex"
        val lookAhead = if (preview || fastReview || providerId == "Strip2") 0L else HOME_LOOKAHEAD_MS
        val result = randomHome.page(page, request, providerId == "NoodleMagazine", lookAhead) { number ->
            if (fastReview) Network.catalogue { source.getMainPage(number, request) }
            else source.getMainPage(number, request)
        } ?: return newHomePageResponse(emptyList(), false)
        val rows = coroutineScope {
            result.items.filter { it.list.isNotEmpty() }.map { row ->
                async {
                    if (fastHome) {
                        val catalogue = row.list.filter { isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url)) }
                            .map { normalizeCard(it) }
                        val ready = fastHomeCards(catalogue)
                        ImagePrefetch.warm(ready, priority = true)
                        return@async row.copy(list = ready)
                    }
                    val visible = cards(row.list, expandTitles = !preview && !requiresListingReview, warmPosters = !preview && !fastReview)
                    val checked = if (requiresListingReview) {
                        when (providerId) {
                            "TubeSafari", "HurtSex" ->
                                withContext(Network.CacheDetail) {
                                    reviewedCards(visible.take(24), reviewDeadline, returnAfter = 6, home = true)
                                }
                            "PornVideos", "RoughXXXTube" ->
                                reviewedCards(visible.take(20), reviewDeadline, returnAfter = 6)
                            "PornoRussia" -> Network.catalogue {
                                withContext(Network.CacheDetail) { reviewedCards(visible, reviewDeadline, home = true) }
                            }
                            "Vpoisk" -> withContext(Network.CacheDetail) {
                                reviewedCards(visible, reviewDeadline, home = true)
                            }
                            else -> reviewedCards(visible, reviewDeadline)
                        }
                    } else visible
                    prefetchCards(checked)
                    ImagePrefetch.warm(checked, priority = true)
                    row.copy(list = if (preview) checked else withResolvedPosters(checked, home = true, missingOnly = fastReview))
                }
            }.awaitAll()
        }.filter { it.list.isNotEmpty() }
        val listed = rows.flatMap { it.list }
        ImagePrefetch.warm(listed.drop(3))
        prefetchCards(listed)
        return newHomePageResponse(rows, result.hasNext)
    }
    override suspend fun search(query:String):List<SearchResponse> = search(query,1).items
    override suspend fun quickSearch(query:String):List<SearchResponse> = search(query,1).items
    private data class FirstSearchBatch(val response: SearchResponseList, val complete: Boolean = true)
    private data class SearchCandidates(
        val cards: List<SearchResponse>,
        val reviewRank: Map<String, Int>,
        val retried: Set<String> = emptySet(),
    )
    private data class SavedSearchPage(
        val response: SearchResponseList,
        val nextSourcePage: Int,
        val canFetch: Boolean,
        val pending: SearchCandidates?,
    )
    private class SearchHistory {
        val mutex = Mutex()
        @Volatile var reuseFirstUntil = System.nanoTime() + LISTING_TIMEOUT_MS * 1_000_000L
        val pages = mutableMapOf<Int, SavedSearchPage>()
        var reviewRank: Map<String, Int> = emptyMap()
        var taxonomy: List<Section>? = null
        val taxonomyEnds = mutableMapOf<String, Int>()
        val termEnds = ConcurrentHashMap<String, Int>()
        val firstPagesByTerm = java.util.Collections.synchronizedMap(BoundedMap<String, SearchResponseList>(12))
    }
    private val searchHistory = BoundedMap<Pair<String, Boolean>, SearchHistory>(32)

    private fun searchKey(card: SearchResponse): String =
        if (source is NoodlePosterSource && (source as? SearchPolicy)?.translateQueries == true) NoodleCatalogue.identity(card.url)
        else Metadata.streakReuploadKey(card.url) ?: Metadata.catalogueKey(providerId, card.url)

    private fun listingKeys(card: SearchResponse): Set<String> =
        if (providerId == "TubeBDSM" || providerId == "HcBDSMX") Metadata.catalogueKeys(providerId, card.url) else setOf(searchKey(card))

    private fun distinctListings(cards: List<SearchResponse>): List<SearchResponse> {
        if (providerId != "TubeBDSM" && providerId != "HcBDSMX") return cards.distinctBy(::searchKey)
        val seen = hashSetOf<String>()
        return cards.filter { card ->
            val keys = listingKeys(card)
            val duplicate = keys.any(seen::contains)
            seen.addAll(keys)
            !duplicate
        }
    }

    private suspend fun upstreamSearch(
        query: String, page: Int, history: SearchHistory, aliases: Set<String>,
        onListing: (SearchResponseList, Boolean) -> Unit,
    ): SearchResponseList {
        suspend fun fetchTerm(term: String): SearchResponseList? {
            if (page > (history.termEnds[term] ?: Int.MAX_VALUE)) return null
            if (page == 1) history.firstPagesByTerm[term]?.let { return it }
            val response = source.search(term, page) ?: return null
            // The fast first page may leave the translations to be merged on scroll. Reuse any
            // upstream first pages already received, and stop each term at its own last page.
            if (page == 1) history.firstPagesByTerm[term] = response
            if (!response.hasNext) history.termEnds.merge(term, page) { old, current -> minOf(old, current) }
            return response
        }
        if (aliases.isEmpty() && ((source as? SearchPolicy)?.translateQueries == false ||
            (source as? AdaptedProvider)?.translateQueries == false)) {
            return (fetchTerm(query) ?: newSearchResponseList(emptyList(), false)).also { onListing(it, true) }
        }
        data class Batch(val response: SearchResponseList?, val error: Exception? = null)
        suspend fun branch(term: String): Batch = try {
            val response = fetchTerm(term)
            if (response != null) {
                onListing(response, term == query)
                val first = response.items.asSequence()
                    .filter { isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url)) }
                    .take(3).map { normalizeCard(it, title = it.name) }.toList()
                ImagePrefetch.warm(first, priority = true)
            }
            Batch(response)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Batch(null, e)
        }
        val russianOnly = (source as? SearchPolicy)?.russianTitlesOnly == true
        val forms = aliases.ifEmpty { Translation.searchForms(query, providerId) }
            .filterNot { russianOnly && Translation.target(it) == "ru" }
        val skipTranslation = russianOnly && Translation.target(query) == "en"
        if (forms.isEmpty() && skipTranslation) {
            return (fetchTerm(query) ?: newSearchResponseList(emptyList(), false)).also { onListing(it, true) }
        }
        val batches = coroutineScope {
            if (forms.isEmpty()) {
                val reviewStart = System.nanoTime() + 10_000_000_000L
                val original = async { branch(query) }
                val translated = async { Translation.translated(query)?.let { branch(it) } }
                val originalFirst = select {
                    original.onAwait { true }
                    translated.onAwait { false }
                }
                val first = if (originalFirst) original.await() else translated.await()
                val other = if (originalFirst) translated else original
                val second = if (requiresListingReview && !first?.response?.items.isNullOrEmpty() && !other.isCompleted) {
                    // Keep enough of the request deadline to validate the results already received.
                    withTimeoutOrNull(remainingMillis(reviewStart)) { other.await() }.also { other.cancel() }
                } else other.await()
                if (originalFirst) listOfNotNull(first, second) else listOfNotNull(second, first)
            } else {
                val terms = listOf(query) + forms.filterNot { it.equals(Metadata.clean(query), ignoreCase = true) }
                terms.map { term ->
                    async {
                        // BDSM-Porn bounds its native requests and can wait for the app's browser check.
                        if (term == query || providerId == "BdsmPorn") branch(term)
                            else RequestLimits.optional(6500) { branch(term) }
                    }
                }.awaitAll().filterNotNull()
            }
        }
        val responses = batches.mapNotNull { it.response }
        history.reviewRank = if (requiresListingReview && responses.count { it.items.isNotEmpty() } > 1) {
            buildMap {
                for (response in responses) response.items.forEachIndexed { index, card ->
                    val key = searchKey(card)
                    put(key, minOf(get(key) ?: Int.MAX_VALUE, index))
                }
            }
        } else emptyMap()
        if (responses.isEmpty() || providerId == "BdsmPorn" && responses.none { it.items.isNotEmpty() }) {
            batches.firstNotNullOfOrNull { it.error }?.let { throw it }
        }
        return newSearchResponseList(responses.flatMap { it.items }, responses.any { it.hasNext })
    }

    private suspend fun taxonomyResults(
        query: String, page: Int, history: SearchHistory, aliases: Set<String>,
    ): List<SearchResponseList> = coroutineScope {
        val terms = aliases.ifEmpty { TaxonomySearch.terms(query) }
        val policy = source as? SearchPolicy
        val includeTaxonomy = if (aliases.isNotEmpty()) policy?.includeGenreTaxonomyResults
            else policy?.includeTaxonomyResults
        if (terms.isEmpty() || includeTaxonomy == false ||
            (aliases.isEmpty() && source is NoodlePosterSource && policy?.translateQueries == false)) {
            return@coroutineScope emptyList()
        }
        val native = source as? RussianProvider
        fun pending(sections: List<Section>) =
            sections.filter { page <= (history.taxonomyEnds[it.path] ?: Int.MAX_VALUE) }.map { section ->
                async {
                    section to RequestLimits.optional(if (aliases.isNotEmpty()) 4500 else 1800) {
                        if (native != null) native.taxonomySearch(section, page)
                        else {
                            (source as? NoodlePosterSource)?.searchCategoryPage(section.path, page)
                                ?: source.getMainPage(page, MainPageRequest(section.name, section.path, false))?.let { home ->
                                    newSearchResponseList(home.items.flatMap { it.list }, home.hasNext)
                                }
                        }
                    }
                }
            }

        fun sectionKey(section: Section): String =
            if (aliases.isEmpty()) TaxonomySearch.kind(section.path) ?: "category"
            else absolute(mainUrl, section.path)?.trimEnd('/') ?: section.path

        val saved = history.taxonomy
        val tasks = if (saved != null) pending(saved) else {
            val declared = (native?.spec?.searchSections.orEmpty() + source.mainPage.map { Section(it.name, it.data) })
                .filter {
                    TaxonomySearch.matches(it.name, terms, expandGenre = aliases.isNotEmpty()) &&
                        (TaxonomySearch.kind(it.path) != null || source is NoodlePosterSource && !it.path.startsWith('/') ||
                            aliases.isNotEmpty() && native != null && it.path.trim('/').isNotEmpty() &&
                            Translation.searchAliases(it.path.trim('/')).any(terms::contains))
                }.distinctBy(::sectionKey)
            val declaredTasks = pending(declared)
            val linked = native?.let {
                RequestLimits.optional(if (aliases.isNotEmpty()) 3000 else 1100) {
                    it.taxonomyLinks(terms, allMatches = aliases.isNotEmpty())
                }
            }.orEmpty()
            val used = declared.mapTo(mutableSetOf(), ::sectionKey)
            val discovered = linked.filter { used.add(sectionKey(it)) }
            history.taxonomy = declared + discovered
            declaredTasks + pending(discovered)
        }
        val replies = tasks.awaitAll()
        for ((section, response) in replies) {
            if (response != null && !response.hasNext) history.taxonomyEnds[section.path] = page
        }
        replies.mapNotNull { it.second }
    }

    private suspend fun combinedSearch(
        query: String, page: Int, history: SearchHistory, onListing: (SearchResponseList, Boolean) -> Unit,
    ): SearchResponseList = coroutineScope {
        val aliases = if (lang in listOf("ru", "en")) {
            Translation.searchAliases(query)
        } else emptySet()
        val matches = async {
            try {
                Result.success(upstreamSearch(query, page, history, aliases, onListing))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        val taxonomy = async { taxonomyResults(query, page, history, aliases) }
        val search = matches.await()
        val feeds = taxonomy.await()
        val original = if (feeds.any { it.items.isNotEmpty() }) search.getOrNull() else search.getOrThrow()
        newSearchResponseList(original?.items.orEmpty() + feeds.flatMap { it.items }, original?.hasNext == true || feeds.any { it.hasNext })
    }

    private suspend fun firstSearchBatch(
        query: String, history: SearchHistory, onListing: (SearchResponseList, Boolean) -> Unit,
    ): FirstSearchBatch = coroutineScope {
        val original = CompletableDeferred<SearchResponseList>()
        val combined = async {
            combinedSearch(query, 1, history) { response, isOriginal ->
                onListing(response, isOriginal)
                if (isOriginal) original.complete(response)
            }
        }
        val mergeBudget = when (providerId) {
            "RoughXXXTube", "TubeBDSM" -> 800L
            else -> FIRST_PAGE_MERGE_MS
        }
        withTimeoutOrNull(mergeBudget) { combined.await() }?.let { return@coroutineScope FirstSearchBatch(it) }

        val (ready, full) = select<Pair<SearchResponseList?, SearchResponseList?>> {
            combined.onAwait { null to it }
            original.onAwait { it to null }
        }
        if (full != null) return@coroutineScope FirstSearchBatch(full)
        val eligible = ready?.items.orEmpty().asSequence()
            .filter { isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url)) }
            .distinctBy(::searchKey).take(SEARCH_PAGE_MINIMUM).count()
        if (eligible < SEARCH_PAGE_MINIMUM) return@coroutineScope FirstSearchBatch(combined.await())

        // Revisit the same source cursor on scroll and merge its translated and taxonomy branches there.
        combined.cancel()
        FirstSearchBatch(checkNotNull(ready), complete = false)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList = RequestLimits.required("Поиск", LISTING_TIMEOUT_MS) {
        val started = System.nanoTime()
        val listingDeadline = started + LISTING_TIMEOUT_MS * 1_000_000L
        val firstPageTarget = started + FIRST_PAGE_TARGET_MS * 1_000_000L
        val allowSparseFollowUp = page == 1 && providerId == "BdsmPorn"
        val minimum = if (allowSparseFollowUp) BDSMPORN_FIRST_PAGE_MINIMUM else SEARCH_PAGE_MINIMUM
        val quickFirstPage = page == 1 && providerId in slowFirstPageSources
        val filtered = ContentPolicy.enabled
        val mustReview = filtered || requiresListingReview
        val historyKey = query to filtered
        if (page < 1 || !ContentPolicy.accepts(query)) return@required newSearchResponseList(emptyList(), false)
        val history = synchronized(searchHistory) {
            val previous = searchHistory[historyKey]
            if (previous != null && (page != 1 || System.nanoTime() < previous.reuseFirstUntil)) previous
            else SearchHistory().also { searchHistory[historyKey] = it }
        }
        history.mutex.withLock {
            history.pages[page]?.let {
                val saved = it.response
                val fresh = saved.items.filter { card ->
                    isListable(card.url) && accepts(card.name, Metadata.cardTags(card.url))
                }.map(::cachedSearchPoster)
                val visible = if (page == 1 && fresh.size != saved.items.size) {
                    SearchPosters.prepare(fresh, listingDeadline, ::repairSearchPoster)
                } else fresh.also { ImagePrefetch.warm(it, priority = true) }
                prefetchCards(visible)
                return@withLock if (filtered == ContentPolicy.enabled) newSearchResponseList(visible, saved.hasNext)
                else newSearchResponseList(emptyList(), false)
            }
            // CloudStream normally calls consecutive pages. Independently requested pages retain
            // the provider's existing numeric cursor behavior.
            val previous = history.pages[page - 1]
            var nextSourcePage = previous?.nextSourcePage ?: page
            var canFetch = previous?.canFetch ?: true
            var pending = previous?.pending
            val seen = history.pages.asSequence().filter { it.key < page }
                .flatMap { it.value.response.items.asSequence() }
                .flatMap { listingKeys(it).asSequence() }.toMutableSet()
            val cards = mutableListOf<SearchResponse>()
            val genre = lang in listOf("ru", "en") && Translation.searchAliases(query).isNotEmpty()
            val expandSparse = mustReview || genre || providerId in setOf("PornoRussia", "BdsmPorn")
            var limit = if (page == 1 && !expandSparse) 1 else MAX_UPSTREAM_PAGES_PER_EXPANSION
            var deadline: Long? = null
            var sparseDeadline: Long? = null
            var completeBatch = true
            var useFastBudget = quickFirstPage
            val early = ConcurrentHashMap<String, Deferred<Review?>>()
            val searchScope = CoroutineScope(coroutineContext)
            var firstPhotos: Job? = null
            fun prepareLeadingCards(response: SearchResponseList, isOriginal: Boolean) {
                val items = response.items
                if (!mustReview || page != 1 || providerId == null || quickFirstPage && !requiresListingReview && !isOriginal) return
                val earlyDeadline = minOf(listingDeadline - 2_000_000_000L, System.nanoTime() + 3_500_000_000L)
                val visible = items.asSequence()
                    .filter { isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url)) }
                    .distinctBy(::searchKey).take(SEARCH_REVIEW_LIMIT).toList()
                synchronized(early) {
                    if (visible.isNotEmpty() && firstPhotos == null) {
                        firstPhotos = searchScope.launch {
                            SearchPosters.precheck(visible.take(SEARCH_POSTER_COUNT).map { normalizeCard(it) })
                        }
                    }
                    for (card in visible) {
                        if (early.size >= SEARCH_REVIEW_LIMIT) break
                        early.computeIfAbsent(videoKey(card.url)) {
                            searchScope.async(Network.CacheDetail) { review(card, earlyDeadline) }
                        }
                    }
                }
            }


            while (cards.size < SEARCH_PAGE_SIZE) {
                val fillingSparsePage = allowSparseFollowUp && cards.size in 1 until minimum
                val followUp = if (fillingSparsePage) {
                    sparseDeadline ?: minOf(
                        listingDeadline - 2_000_000_000L,
                        System.nanoTime() + BDSM_SPARSE_SEARCH_BUDGET_MS * 1_000_000L,
                    ).also { sparseDeadline = it }
                } else null
                val candidates: SearchCandidates
                if (pending != null) candidates = pending else {
                    if (!canFetch || limit == 0) break
                    history.reviewRank = emptyMap()
                    val first = if (useFastBudget && nextSourcePage == 1 && deadline == null) {
                        firstSearchBatch(query, history, ::prepareLeadingCards)
                    } else null
                    val fetchDeadline = followUp ?: deadline
                    val result = first?.response ?: if (fetchDeadline == null) {
                        combinedSearch(query, nextSourcePage, history, ::prepareLeadingCards)
                    } else RequestLimits.optional(remainingMillis(fetchDeadline)) {
                        combinedSearch(query, nextSourcePage, history, ::prepareLeadingCards)
                    }
                    if (result == null) break
                    completeBatch = first?.complete != false
                    canFetch = !completeBatch || result.hasNext
                    if (completeBatch) nextSourcePage++
                    limit--
                    candidates = SearchCandidates(distinctListings(result.items), history.reviewRank)
                }
                val budget = if (mustReview) REQUIRED_SEARCH_REVIEW_BUDGET_MS else SEARCH_REVIEW_BUDGET_MS
                val reviewDeadline = followUp?.let { minOf(it, System.nanoTime() + budget * 1_000_000L) } ?: deadline ?: minOf(
                    listingDeadline - 2_000_000_000L,
                    System.nanoTime() + budget * 1_000_000L,
                ).also { deadline = it }
                val available = candidates.cards.filter {
                    listingKeys(it).none(seen::contains) && isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url))
                }
                val count = SEARCH_PAGE_SIZE - cards.size
                val batch = available.take(count)
                val fastDeadline = if (useFastBudget && batch.size >= SEARCH_PAGE_MINIMUM) {
                    minOf(reviewDeadline, maxOf(System.nanoTime() + 250_000_000L, firstPageTarget - 400_000_000L))
                } else reviewDeadline
                var checked = prepareSearch(batch, fastDeadline, candidates.reviewRank, early, page == 1, mustReview)
                if (checked.isEmpty() && fastDeadline < reviewDeadline) {
                    useFastBudget = false
                    checked = prepareSearch(batch, reviewDeadline, candidates.reviewRank, early, page == 1, mustReview)
                }
                if (checked.isEmpty() && !completeBatch) {
                    useFastBudget = false
                    deadline = null
                    limit++
                    continue
                }
                // Retry unconfirmed strict candidates once, after cards that have not been checked yet.
                val checkedKeys = checked.mapTo(hashSetOf(), ::searchKey)
                val retry = if (mustReview) batch.filter {
                    val key = searchKey(it)
                    key !in checkedKeys && key !in candidates.retried && savedReview(it.url)?.allowed != false
                } else emptyList()
                val unchecked = available.drop(count)
                val rest = unchecked + retry
                pending = rest.takeIf { it.isNotEmpty() }?.let {
                    candidates.copy(cards = it, retried = candidates.retried + retry.map(::searchKey))
                }
                cards += checked
                checked.forEach { seen.addAll(listingKeys(it)) }
                val canFillSparsePage = allowSparseFollowUp && cards.size in 1 until minimum &&
                    (pending != null || canFetch) && sparseDeadline?.let { remainingMillis(it) > 0 } != false
                if (!completeBatch || cards.size >= minimum ||
                    !canFillSparsePage && remainingMillis(reviewDeadline) <= 0 ||
                    unchecked.isEmpty() && retry.isNotEmpty()) break
            }

            if (providerId == "PornoRussia" && page == 1 && completeBatch && pending == null &&
                canFetch && cards.size in 1..minimum
            ) {
                // A catalogue cursor can lead past the last match. Check one more batch while
                // the first result is still being built, and keep any new cards for scrolling.
                val lookAhead = RequestLimits.optional(minOf(450L, remainingMillis(listingDeadline))) {
                    combinedSearch(query, nextSourcePage, history) { _, _ -> }
                }
                if (lookAhead != null) {
                    nextSourcePage++
                    canFetch = lookAhead.hasNext
                    val fresh = distinctListings(lookAhead.items).filter {
                        listingKeys(it).none(seen::contains) && isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url))
                    }
                    pending = fresh.takeIf { it.isNotEmpty() }?.let { SearchCandidates(it, history.reviewRank) }
                }
            }

            early.values.forEach { it.cancel() }
            prefetchCards(cards)
            val coverDeadline = if (useFastBudget) minOf(listingDeadline,
                maxOf(System.nanoTime() + 400_000_000L, firstPageTarget)) else listingDeadline
            val prepared = if (page == 1) SearchPosters.prepare(cards, coverDeadline, ::repairSearchPoster, ::queueHomePoster)
                else cards.also { ImagePrefetch.warm(it, priority = true) }
            firstPhotos?.cancel()
            if (filtered != ContentPolicy.enabled) return@withLock newSearchResponseList(emptyList(), false)
            val response = newSearchResponseList(prepared, pending != null || canFetch)
            if (page == 1) {
                val haveCoverUrls = prepared.isNotEmpty() && prepared.take(SEARCH_POSTER_COUNT).all { !it.posterUrl.isNullOrBlank() }
                val reuseFor = when {
                    haveCoverUrls && prepared.size >= SEARCH_PAGE_MINIMUM -> 20_000_000_000L
                    haveCoverUrls && completeBatch -> 5_000_000_000L
                    else -> 0L
                }
                history.reuseFirstUntil = if (reuseFor > 0L) System.nanoTime() + reuseFor else 0L
            }
            if (previous != null) {
                val exhausted = response.items.isEmpty() && !response.hasNext
                if (previous.pending != null || exhausted && previous.response.hasNext) {
                    val earlier = if (exhausted) newSearchResponseList(previous.response.items, false) else previous.response
                    history.pages[page - 1] = previous.copy(response = earlier, pending = null)
                }
            }
            history.pages[page] = SavedSearchPage(response, nextSourcePage, canFetch, pending)
            response
        }
    }
    private val cardBatch = Semaphore(1)
    private data class CardKey(val url: String, val filtered: Boolean)
    private data class OpenedCard(
        val time: Long, val detail: MovieLoadResponse, val pending: List<SearchResponse>,
        val late: Deferred<List<SearchResponse>>?,
    )
    private val opened = java.util.Collections.synchronizedMap(BoundedMap<CardKey, OpenedCard>(12))
    private val preparing = ConcurrentHashMap<CardKey, CompletableDeferred<Unit>>()
    private val recommendationFetchPermits = Semaphore(1)

    private fun snapshot(card: MovieLoadResponse) =
        card.copy(trailers = card.trailers.toMutableList(), syncData = card.syncData.toMutableMap())

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun cachedCard(key: CardKey): MovieLoadResponse? {
        val (time, card, pending, late) = opened[key] ?: return null
        if (System.nanoTime() - time > 20_000_000_000L || !isListable(key.url) ||
            !accepts(card.name, card.tags.orEmpty() + Metadata.cardTags(key.url), card.plot)) return null
        return snapshot(card).also { fresh ->
            val newlyVerified = pending.filter { savedReview(it.url)?.allowed == true }
            val extra = if (late?.isCompleted == true && !late.isCancelled) late.getCompleted() else emptyList()
            fresh.recommendations = distinctListings(card.recommendations.orEmpty() + newlyVerified + extra).filter {
                isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url))
            }
        }
    }

    private fun prefetchCards(cards: List<SearchResponse>) {
        if (providerId == null || cards.isEmpty() || !cardBatch.tryAcquire()) return
        if (!cardPrefetchSlots.tryAcquire()) {
            cardBatch.release()
            return
        }
        detailPrefetch.launch {
            try {
                for (card in cards.take(3)) {
                    val key = CardKey(card.url, ContentPolicy.enabled)
                    if (cachedCard(key) == null && isListable(card.url)) {
                        val ready = CompletableDeferred<Unit>()
                        preparing[key] = ready
                        try {
                            RequestLimits.optional(3500) { loadCard(key, background = true) }
                        } finally {
                            ready.complete(Unit)
                            preparing.remove(key, ready)
                        }
                    }
                }
            } finally {
                cardPrefetchSlots.release()
                cardBatch.release()
            }
        }
    }

    override suspend fun load(url: String): LoadResponse = RequestLimits.required("Карточка") {
        val key = CardKey(url, ContentPolicy.enabled)
        try {
            cachedCard(key)?.let { return@required it }
            val prefetch = preparing[key] ?: return@required loadCard(key, background = false)
            supervisorScope {
                val foreground = async { loadCard(key, background = false) }
                select {
                    prefetch.onAwait {
                        cachedCard(key)?.also { foreground.cancel() } ?: foreground.await()
                    }
                    foreground.onAwait { it }
                }
            }
        } catch (e: ErrorLoadingException) {
            if (excludedDetails.containsMatchIn(e.message.orEmpty())) {
                reviews[CardKey(videoKey(url), key.filtered)] = System.nanoTime() to Review(false, null)
            }
            if (providerId == "TubeSafari" && e.message == "Видео удалено или недоступно") {
                removedVideos[videoKey(url)] = System.nanoTime()
            }
            throw e
        }
    }

    private val recommendationPrefetch = Semaphore(1)

    private fun prefetchRecommendations(cards: List<SearchResponse>) {
        if (cards.isEmpty() || !recommendationPrefetch.tryAcquire()) return
        detailPrefetch.launch {
            try {
                val deadline = System.nanoTime() + 4_500_000_000L
                cards.take(6).forEach { card ->
                    if (remainingMillis(deadline) > 0) review(card, deadline)
                }
            } finally {
                recommendationPrefetch.release()
            }
        }
    }

    private suspend fun recommendationCandidates(url: String, items: List<SearchResponse>): List<SearchResponse> {
        val current = Metadata.catalogueKeys(providerId, url)
        return distinctListings(cards(items, expandTitles = false, warmPosters = false)
            .filterNot { listingKeys(it).any(current::contains) })
    }

    private fun checkLateRecommendations(
        key: CardKey, fetch: Deferred<List<SearchResponse>>,
    ): Deferred<List<SearchResponse>> = detailPrefetch.async {
        RequestLimits.optional(5_000) {
            val items = recommendationCandidates(key.url, fetch.await())
            if (key.filtered != ContentPolicy.enabled) emptyList()
            else if (!key.filtered) items
            else reviewedCards(items.take(10), System.nanoTime() + 4_500_000_000L)
        }.orEmpty()
    }

    private suspend fun loadCard(key: CardKey, background: Boolean): LoadResponse = coroutineScope {
        val url = key.url
        val related = CardRecommendations(detailPrefetch, recommendationFetchPermits)
        val saved = savedReview(url, DETAIL_MAX_AGE_NANOS)?.detail as? MovieLoadResponse
        val network = if (background) Network.CacheDetail else Network.OpeningDetail + Network.CacheDetail
        val result = saved?.copy(trailers = saved.trailers.toMutableList(), syncData = saved.syncData.toMutableMap()) ?:
            withContext(network + related) { source.load(url) }
            ?: throw ErrorLoadingException("Источник не вернул карточку")
        val listedTags = Metadata.cardTags(url)
        val tagsSource = (source as? DetailTagSource) ?: (source as? AdaptedProvider)?.detailTagSource
        val missingTags = if (tagsSource != null && result.tags.isNullOrEmpty()) {
            async { RequestLimits.optional(5700) { tagsSource.missingTags(url) }.orEmpty() }
        } else null
        if (missingTags == null && !accepts(result.name, result.tags.orEmpty() + listedTags, result.plot)) {
            throw ErrorLoadingException("Видео скрыто фильтром категорий")
        }
        result.plot=Metadata.description(result.plot,result.name)
        result.posterUrl=Metadata.choosePoster(url,result.posterUrl)
        val initialRecommendations = result.recommendations.orEmpty()
        val recommendations = async {
            val visible = recommendationCandidates(url, initialRecommendations)
            var pending = emptyList<SearchResponse>()
            val checked = if (!ContentPolicy.enabled) visible else {
                val budget = if (background) RECOMMENDATION_REVIEW_MS else 120L
                val deadline = System.nanoTime() + budget * 1_000_000L
                val candidates = visible.filter { savedReview(it.url) == null }.take(10)
                val verified = withContext(Network.CacheDetail) { reviewedCards(candidates, deadline) }.associateBy(::searchKey)
                pending = candidates.filter { savedReview(it.url) == null }
                visible.mapNotNull { card ->
                    verified[searchKey(card)] ?: card.takeIf { savedReview(it.url)?.allowed == true }
                }
            }
            if (source is PosterSource) checked.filterIsInstance<MovieSearchResponse>()
                .filter { it.posterUrl.isNullOrBlank() }.take(3).forEach(::queuePoster)
            checked to pending
        }
        if(result is MovieLoadResponse) {
            val headers = Network.imageHeaders(result.posterUrl, url) + result.posterHeaders.orEmpty()
            val provider = source as? PosterSource
            val existing = result.posterUrl
            val ready = existing != null && (PosterRequests.confirmed(existing, headers) ||
                existing.startsWith("file:") && runCatching { File(URI(existing)).isFile }.getOrDefault(false))
            val poster = if (provider == null || ready) existing else {
                val budget = when {
                    existing.isNullOrBlank() || PosterRequests.knownUnavailable(existing, headers) -> 1600L
                    provider is NoodlePosterSource -> 300L
                    else -> 900L
                }
                resolvePoster(provider, url, existing, headers, timeoutMs = budget)?.takeUnless {
                    PosterRequests.knownUnavailable(it, headers)
                } ?: existing.also {
                    queuePoster(newMovieSearchResponse(result.name, url, TvType.NSFW) {
                        posterUrl = existing
                        posterHeaders = headers
                    })
                }
            }
            result.posterHeaders = if (poster != null && poster != result.posterUrl) {
                Metadata.rememberPoster(url, poster)
                result.posterUrl = poster
                resolvedPosterHeaders(poster, url, headers)
            } else headers
            if (missingTags == null) ImagePrefetch.warm(result.posterUrl, result.posterHeaders.orEmpty())
        }
        val tags = missingTags?.await() ?: result.tags.orEmpty()
        if (missingTags != null) {
            if (!accepts(result.name, tags + listedTags, result.plot)) throw ErrorLoadingException("Видео скрыто фильтром категорий")
            if (result is MovieLoadResponse) ImagePrefetch.warm(result.posterUrl, result.posterHeaders.orEmpty())
        }
        result.tags = tags.mapNotNull(Metadata::tag).distinctBy { it.lowercase() }
        val (verified, pending) = recommendations.await()
        result.recommendations = verified
        if (result is MovieLoadResponse && key.filtered == ContentPolicy.enabled) {
            val late = related.start()?.let { checkLateRecommendations(key, it) }
            opened[key] = OpenedCard(System.nanoTime(), snapshot(result), pending, late)
        }
        prefetchRecommendations(pending)
        ImagePrefetch.warm(result.recommendations.orEmpty())
        result
    }
    override suspend fun loadLinks(data:String,isCasting:Boolean,subtitleCallback:(SubtitleFile)->Unit,callback:(ExtractorLink)->Unit):Boolean = RequestLimits.required("Плеер",45_000) {
        val emitted = java.util.concurrent.atomic.AtomicBoolean()
        val rejected = java.util.concurrent.atomic.AtomicReference<Int>()
        val resolutions = if (providerId in uniqueResolutions) ConcurrentHashMap.newKeySet<Int>() else null
        try {
            coroutineScope {
                source.loadLinks(data, isCasting, subtitleCallback) { link ->
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        val interceptor = if (link.isM3u8) source.getVideoInterceptor(link) else null
                        val result = QualityLinks.select(link, interceptor)
                        result.rejectedStatus?.let { rejected.compareAndSet(null, it) }
                        for (choice in result.links) {
                            // The same resolution can be available as both MP4 and HLS.
                            if (resolutions != null && choice.name.isEmpty() && choice.quality > 0 &&
                                choice.quality != Qualities.Unknown.value && !resolutions.add(choice.quality)) continue
                            callback(choice)
                            emitted.set(true)
                        }
                    }
                }
            }
            if (!emitted.get()) rejected.get()?.let { throw Playback.mediaError(it) }
        } catch (e: ErrorLoadingException) {
            if (!emitted.get() && providerId in tracksRemovedVideos && Playback.missingMedia(e)) {
                removedVideos[videoKey(data)] = System.nanoTime()
            }
            throw e
        }
        if (emitted.get()) removedVideos.remove(videoKey(data))
        emitted.get()
    }
    override fun getVideoInterceptor(extractorLink:ExtractorLink):Interceptor?=source.getVideoInterceptor(extractorLink)
}
