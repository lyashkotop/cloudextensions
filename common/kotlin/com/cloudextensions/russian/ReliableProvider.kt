package com.cloudextensions.russian

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor

private const val HOME_LISTING_SLOTS = 5
private const val TUBE_ROW_SLOTS = 4
private const val DEFAULT_ROW_SLOTS = 3
private const val TUBE_SEARCH_MS = 32_000L
private const val TUBE_LISTING_MS = 30_000L
private const val POSTER_PADDING_MS = 500L
private const val TITLE_SLOTS = 4
private const val REMOVED_CACHE_SIZE = 128
private const val REMOVED_TTL_NS = 300_000_000_000L
private const val TITLE_TIMEOUT_MS = 2500L
private const val TITLE_BUDGET_NS = 3_000_000_000L
private const val POSTER_SLOTS = 12
private const val POSTER_CACHE_SIZE = 256
private const val POSTER_TTL_NS = 90_000_000_000L
private const val POSTER_QUEUE_SIZE = 48
private const val NOODLE_WORKERS = 3
private const val REVIEW_CACHE_SIZE = 128
private const val MAX_REVIEW_SLOTS = 12
private const val HIGH_REVIEW_SLOTS = 8
private const val STANDARD_REVIEW_SLOTS = 6
private const val DEFAULT_REVIEW_SLOTS = 4
private const val HOME_REVIEW_SLOTS = 12
private const val CARD_REVIEW_MS = 3500L
private const val DRAIN_MS = 300L
private const val TUBE_BATCH = 5
private const val DEFAULT_BATCH = 6
private const val HOME_CACHE_SIZE = 16
private const val HOME_CANDIDATES = 18
private const val HOME_BATCH = 4
private const val HOME_MINIMUM = 4
private const val HOME_CHECK_NS = 6_000_000_000L
private const val HOME_SAMPLE = 12
private const val TUBE_QUEUE_MS = 9_000L
private const val FETCH_MS = 3_000L
private const val COVER_NS = 1_200_000_000L
private const val HOME_RESERVE_NS = 6_000_000_000L
private const val LARGE_ROW_SIZE = 24
private const val ROW_SIZE = 20
private const val PRIORITY_CARDS = 3
private const val SEARCH_HISTORY_SIZE = 32
private const val SEARCH_SAMPLE = 3
private const val EXTENDED_REVIEW_MS = 10_000L
private const val DEFAULT_REVIEW_MS = 6_500L
private const val REVIEW_START_NS = 10_000_000_000L
private const val ALIAS_MS = 3000L
private const val QUERY_MS = 2200L
private const val SAFARI_MS = 800L
private const val RELATED_MS = 3_500L
private const val RELATED_DETAIL_MS = 2_000L
private const val INITIAL_REVIEW_NS = 3_500_000_000L
private const val SPARSE_RESERVE_NS = 4_500_000_000L
private const val RECHECK_RESERVE_NS = 750_000_000L
private const val BUFFER_PAGES = 3
private const val RECHECK_LIMIT = 6
private const val RECHECK_MS = 1_250L
private const val RECHECK_NS = 2_000_000_000L
private const val EXTRA_NS = 250_000_000L
private const val LISTING_RESERVE_NS = 2_000_000_000L
private const val RELATED_MARGIN_NS = 500_000_000L
private const val NOODLE_COVER_MS = 3_400L
private const val FIRST_PAGE_MARGIN_NS = 400_000_000L
private const val OPEN_CARD_LIMIT = 12
private const val RECOMMENDATION_CACHE_SIZE = 72
private const val DETAIL_SAMPLE = 3
private const val DETAIL_MS = 3500L
private const val TAGS_MS = 5700L
private const val STRIP_DETAIL_MS = 6_000L
private const val EBALKA_DETAIL_MS = 2_000L
private const val NOODLE_DETAIL_MS = 5_500L
private const val NS_PER_MS = 1_000_000L
private const val DETAIL_MARGIN_NS = 950_000_000L
private const val POSTER_SAMPLE = 3
private const val STRIP_POSTER_MS = 1_900L
private const val HOME_POSTER_MS = 350L
private const val NOODLE_POSTER_MS = 4_800L
private const val REPLACEMENT_MS = 1_600L
private const val PLAYER_TIMEOUT_MS = 45_000L

private const val DETAIL_MAX_AGE_NANOS = 75_000_000_000L
private const val DETAIL_PREFETCH_HEDGE_MS = 40L
private const val SEARCH_REVIEW_LIMIT = 7
private const val SEARCH_PAGE_MINIMUM = 5
private const val BDSMPORN_FIRST_PAGE_MINIMUM = 8
private const val BDSMPORN_FIRST_PAGE_REVIEW_TARGET = 12
private const val BDSMPORN_SPARSE_BUDGET_MS = 4_400L
private const val BDSMPORN_RELATED_RESERVE_MS = 4_000L
private const val SPARSE_SEARCH_RECHECK_MS = 5_500L
private val higherReviewConcurrency =
    setOf(
        "HurtSex",
        "PornVideos",
        "RoughXXXTube",
        "Strip2",
        "ThisVid",
        "TubeBDSM",
        "TubeSafari",
        "Vpoisk",
        "XHamster",
        "Xnxx",
    )
private const val SEARCH_PAGE_SIZE = 20
private const val FIRST_PAGE_EXTRA_MS = 1_200L
private const val SEARCH_POSTER_COUNT = 3
private const val NOODLE_SEARCH_PAGE_SIZE = 12
private const val NOODLE_SEARCH_POSTER_BUDGET_MS = 10_000L
private const val VERIFIED_SEARCH_CACHE_NANOS = 86_400_000_000_000L
private const val SEARCH_CACHE_NANOS = 20_000_000_000L
private const val MAX_UPSTREAM_PAGES_PER_EXPANSION = 4
private const val SEARCH_REVIEW_BUDGET_MS = 1_600L
private const val REQUIRED_SEARCH_REVIEW_BUDGET_MS = 6_000L
private const val LISTING_TIMEOUT_MS = 22_000L
private val slowFirstPageSources =
    setOf(
        "Vpoisk",
        "BoundHub",
        "ThisVid",
        "HcBDSMX",
        "XRares",
        "PornoRussia",
        "SickR",
        "Huyamba",
        "ProstoPorno",
        "Strip2",
        "RoughXXXTube",
        "XHamster",
        "NoodleMagazine",
        "TubeBDSM",
        "TubeSafari",
    )
private const val FIRST_PAGE_TARGET_MS = 3_000L
private const val FIRST_PAGE_MERGE_MS = 1_700L
private const val TAXONOMY_PAGE_TIMEOUT_MS = 4_500L
private val russianLetters = Regex("[А-Яа-яЁё]")
private val englishLetters = Regex("[A-Za-z]")
private val uniqueResolutions = setOf("Beeg", "EPorner", "TubeBDSM")
private val tracksRemovedVideos = setOf("HcBDSMX", "HurtSex", "PornVideos", "TubeSafari")
internal val recommendFromSearch =
    setOf("Ebalka", "HurtSex", "NoodleMagazine", "PornVideos", "PornoRussia", "TubeBDSM")
private const val HOME_LOOKAHEAD_MS = 600L
private const val HOME_LISTING_BUDGET_MS = 5_000L
private const val HOME_QUEUED_LISTING_BUDGET_MS = 6_000L
private const val HOME_REVIEW_BUDGET_MS = 3_500L
private const val HOME_REVIEW_BATCH_SIZE = 3
private const val HOME_RESPONSE_CACHE_AGE_NANOS = 25_000_000_000L
private const val PERDOL_HOME_RECOVERY_AGE_NANOS = 120_000_000_000L
const val RECOMMENDATION_LIMIT = 12
private const val RECOMMENDATION_REVIEW_MS = 3_500L
private const val EXISTING_POSTER_REPAIR_MS = 250L
private val cardPrefetchSlots = Semaphore(2)

/** UI request bounds and one real preview shared by the search and detail response. */
open class ReliableProvider(
    private val source: MainAPI,
    private val providerId: String? = (source as? RussianProvider)?.spec?.id,
) : MainAPI() {
    override var name: String
        get() = source.name
        set(value) {
            source.name = value
        }

    override var mainUrl: String
        get() = source.mainUrl
        set(value) {
            source.mainUrl = value
        }

    override var lang: String
        get() = source.lang
        set(value) {
            source.lang = value
        }

    override val supportedTypes
        get() = source.supportedTypes

    override val hasMainPage
        get() = source.hasMainPage

    private val quickHomepage = HomeCatalogue.supports(providerId)
    private val homeListingPriority = HomeCatalogue.needsListingPriority(providerId)
    private val homeListingSlots = Semaphore(HOME_LISTING_SLOTS)
    private val homeRowReviewSlots =
        Semaphore(if (providerId == "TubeBDSM") TUBE_ROW_SLOTS else DEFAULT_ROW_SLOTS)
    override val mainPage
        get() =
            if (quickHomepage && providerId != null) {
                HomeCatalogue.sections(providerId, mainUrl, source.mainPage)
            } else source.mainPage

    override val hasQuickSearch
        get() = source.hasQuickSearch

    override val hasDownloadSupport
        get() = source.hasDownloadSupport

    override val hasChromecastSupport
        get() = source.hasChromecastSupport

    override val vpnStatus
        get() = source.vpnStatus

    private val titleLanguage
        get() = (source as? SearchPolicy)?.preferredTitleLanguage.orEmpty()

    private val preferRussianSearch
        get() = providerId == "NoodleMagazine"

    override val searchTimeoutMs: Long?
        get() = if (providerId == "TubeBDSM") TUBE_SEARCH_MS else source.searchTimeoutMs

    private val searchBudgetMs
        get() = if (providerId == "TubeBDSM") TUBE_LISTING_MS else LISTING_TIMEOUT_MS

    private val searchPosterReserveMs
        get() = if (preferRussianSearch) NOODLE_SEARCH_POSTER_BUDGET_MS + POSTER_PADDING_MS else 0L

    private val titlePermits = Semaphore(TITLE_SLOTS)
    private val requiresListingReview
        get() =
            (source as? SearchPolicy)?.requiresListingReview == true ||
                (source as? AdaptedProvider)?.requiresListingReview == true

    private val requiresSearchReview
        get() =
            (source as? SearchPolicy)?.requiresSearchReview == true ||
                (source as? AdaptedProvider)?.requiresSearchReview == true

    private val aggregateSearch
        get() = providerId == "TubeBDSM" || providerId == "TubeSafari"

    private suspend fun <T> aggregateCatalogue(block: suspend () -> T): T =
        if (aggregateSearch) Network.catalogue(block) else block()

    private val searchMetadataSource
        get() =
            source as? SearchMetadataSource ?: (source as? AdaptedProvider)?.searchMetadataSource

    private val contentFilterEnabled
        get() = ContentPolicy.enabledFor(providerId)

    private fun accepts(title: String, tags: List<String>, description: String? = null) =
        ContentPolicy.accepts(title, tags, description, providerId)

    private val removedVideos =
        java.util.Collections.synchronizedMap(BoundedMap<String, Long>(REMOVED_CACHE_SIZE))

    private fun isAvailable(url: String): Boolean {
        val removedAt = removedVideos[videoKey(url)] ?: return true
        return System.nanoTime() - removedAt >= REMOVED_TTL_NS
    }

    private fun isListable(url: String): Boolean =
        isAvailable(url) && savedReview(url)?.allowed != false

    private fun normalizeCard(
        card: SearchResponse,
        image: String? =
            card.posterUrl?.takeIf { it.startsWith("file:") }
                ?: Metadata.rememberPoster(card.url, card.posterUrl),
        title: String = Metadata.title(card.url, listOf(card.name), language = titleLanguage),
    ): SearchResponse {
        if (card !is MovieSearchResponse) return card
        val listingImage = (source as? NoodlePosterSource)?.listingPoster(image) ?: image
        val headers =
            when {
                listingImage?.startsWith("file:") == true -> emptyMap()
                listingImage != null && listingImage != image ->
                    resolvedPosterHeaders(listingImage, card.url, card.posterHeaders.orEmpty())
                else ->
                    Network.imageHeaders(listingImage, mainUrl.trimEnd('/') + "/") +
                        card.posterHeaders.orEmpty()
            }
        return card.copy(name = title, posterUrl = listingImage, posterHeaders = headers)
    }

    private suspend fun expandTitle(card: SearchResponse, deadline: Long): String? =
        titlePermits.withPermit {
            val budget =
                minOf(
                    TITLE_TIMEOUT_MS,
                    ((deadline - System.nanoTime()) / NS_PER_MS).coerceAtLeast(1),
                )
            RequestLimits.optional(budget) {
                    if (source is SearchPolicy) source.fullTitle(card.url)
                    else {
                        val page = Network.page(PageRequest(card.url), mainUrl)
                        Metadata.detail(
                                page,
                                SiteSpec("title", name, mainUrl, ".none", "a", "h1", emptyList()),
                            )
                            .title
                    }
                }
                ?.takeIf { it.isNotBlank() }
        }

    private suspend fun cards(
        items: List<SearchResponse>,
        expandTitles: Boolean = true,
        warmPosters: Boolean = true,
    ): List<SearchResponse> = coroutineScope {
        val deadline = System.nanoTime() + TITLE_BUDGET_NS
        val allowed =
            distinctListings(
                items.filter { isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url)) }
            )
        val posters = allowed.map { card -> normalizeCard(card, title = card.name) }
        if (warmPosters) ImagePrefetch.warm(posters, priority = true)
        val titles =
            allowed.map { card ->
                if (expandTitles && Metadata.isTruncatedTitle(card.name))
                    async { expandTitle(card, deadline) }
                else null
            }
        posters.mapIndexedNotNull { index, card ->
            val expanded = titles[index]?.await()
            val title =
                Metadata.title(
                    card.url,
                    listOf(expanded ?: card.name),
                    language = titleLanguage,
                    fromDetail = expanded != null,
                )
            if (!accepts(title, Metadata.cardTags(card.url))) return@mapIndexedNotNull null
            if (card is MovieSearchResponse && title != card.name) card.copy(name = title) else card
        }
    }

    private val posterPermits = Semaphore(POSTER_SLOTS)

    private data class PosterKey(
        val video: String,
        val poster: String?,
        val headers: Map<String, String>,
    )

    private val resolvedPosters =
        java.util.Collections.synchronizedMap(
            BoundedMap<PosterKey, Pair<Long, String>>(POSTER_CACHE_SIZE)
        )

    private fun cachedPoster(key: PosterKey): String? =
        resolvedPosters[key]
            ?.takeIf {
                System.nanoTime() - it.first < POSTER_TTL_NS &&
                    (!it.second.startsWith("file:") ||
                        runCatching { File(URI(it.second)).isFile }.getOrDefault(false))
            }
            ?.second

    private suspend fun resolvePoster(
        provider: PosterSource,
        url: String,
        poster: String?,
        headers: Map<String, String>,
        home: Boolean = false,
        timeoutMs: Long = provider.posterTimeoutMs,
    ): String? {
        val key = PosterKey(videoKey(url), poster, headers.toMap())
        cachedPoster(key)?.let {
            return it
        }
        suspend fun resolve() =
            if (home) provider.resolveHomePoster(url, poster, headers)
            else provider.resolvePoster(url, poster, headers)
        val resolved =
            if (!home && preferRussianSearch) {
                posterPermits.withPermit { RequestLimits.optional(timeoutMs) { resolve() } }
            } else RequestLimits.optional(timeoutMs) { posterPermits.withPermit { resolve() } }
        if (resolved != null && resolved != poster)
            resolvedPosters[key] = System.nanoTime() to resolved
        return resolved
    }

    private val queuedHomePosters = ConcurrentHashMap.newKeySet<String>()
    private val detailPrefetch =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + Network.Background)
    private val pendingHomePosters by lazy {
        Channel<MovieSearchResponse>(POSTER_QUEUE_SIZE).also { queue ->
            repeat(if (source is NoodlePosterSource) NOODLE_WORKERS else 2) {
                detailPrefetch.launch {
                    val provider = source as? PosterSource ?: return@launch
                    for (card in queue) {
                        try {
                            val headers = card.posterHeaders.orEmpty()
                            val poster = resolvePoster(provider, card.url, card.posterUrl, headers)
                            if (poster != null && poster != card.posterUrl) {
                                Metadata.rememberPoster(card.url, poster)
                                ImagePrefetch.warm(
                                    poster,
                                    resolvedPosterHeaders(poster, card.url, headers),
                                )
                            }
                        } catch (_: LinkageError) {} finally {
                            queuedHomePosters.remove(videoKey(card.url))
                        }
                    }
                }
            }
        }
    }

    private fun queueHomePoster(card: MovieSearchResponse) {
        if (source !is NoodlePosterSource && providerId != "Strip2") return
        queuePoster(card)
    }

    private fun queuePoster(card: MovieSearchResponse) {
        val key = videoKey(card.url)
        if (queuedHomePosters.add(key) && pendingHomePosters.trySend(card).isFailure) {
            queuedHomePosters.remove(key)
        }
    }

    private fun resolvedPosterHeaders(
        poster: String,
        url: String,
        headers: Map<String, String>,
    ): Map<String, String> =
        if (poster.startsWith("file:")) emptyMap()
        else Network.replacementImageHeaders(poster, url, headers)

    private fun fastHomeCards(items: List<SearchResponse>): List<SearchResponse> =
        items.mapIndexed { index, card ->
            if (card !is MovieSearchResponse) return@mapIndexed card
            val headers = card.posterHeaders.orEmpty()
            val original = card.posterUrl
            val resolved = cachedSearchPoster(card).posterUrl
            if (resolved != null && resolved != original) {
                card.copy(
                    posterUrl = resolved,
                    posterHeaders = resolvedPosterHeaders(resolved, card.url, headers),
                )
            } else {
                if (
                    original.isNullOrBlank() ||
                        (index < PRIORITY_CARDS && !PosterRequests.confirmed(original, headers)) ||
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
        val poster =
            if (provider is NoodlePosterSource && preferRussianSearch) {
                Network.catalogue {
                    resolvePoster(provider, card.url, card.posterUrl, headers, timeoutMs = 7_800L)
                }
            } else resolvePoster(provider, card.url, card.posterUrl, headers)
        if (poster == null || poster == card.posterUrl) {
            return if (provider is NoodlePosterSource) card
            else SearchPosters.repairFromDetail(card)
        }
        Metadata.rememberPoster(card.url, poster)
        return card.copy(
            posterUrl = poster,
            posterHeaders = resolvedPosterHeaders(poster, card.url, headers),
        )
    }

    private fun cachedSearchPoster(item: SearchResponse): SearchResponse {
        if (
            item !is MovieSearchResponse ||
                (source !is NoodlePosterSource && providerId != "Strip2")
        )
            return item
        val headers = item.posterHeaders.orEmpty()
        val original = item.posterUrl
        val image =
            (source as? NoodlePosterSource)?.cachedCover(item.url)
                ?: cachedPoster(PosterKey(videoKey(item.url), original, headers))
                ?: (source as? NoodlePosterSource)?.listingPoster(original)?.takeUnless {
                    it == original
                }
                ?: return item
        return item.copy(
            posterUrl = image,
            posterHeaders = resolvedPosterHeaders(image, item.url, headers),
        )
    }

    private suspend fun prepareNoodleSearchPosters(
        items: List<SearchResponse>
    ): List<SearchResponse> =
        SearchPosters.prepareAll(items, NOODLE_SEARCH_POSTER_BUDGET_MS, ::repairSearchPoster).also {
            ImagePrefetch.warm(it, priority = true)
        }

    private suspend fun withResolvedPosters(
        items: List<SearchResponse>,
        missingOnly: Boolean = false,
        home: Boolean = false,
    ): List<SearchResponse> = coroutineScope {
        val provider = source as? PosterSource ?: return@coroutineScope items
        items
            .mapIndexed { index, item ->
                async {
                    if (
                        item !is MovieSearchResponse ||
                            (missingOnly && !item.posterUrl.isNullOrBlank())
                    )
                        return@async item
                    val headers = item.posterHeaders.orEmpty()
                    val original = item.posterUrl
                    val poster =
                        if (
                            provider.reuseConfirmedPosters &&
                                original != null &&
                                PosterRequests.confirmed(original, headers)
                        ) {
                            original
                        } else {
                            resolvePoster(provider, item.url, original, headers, home)
                        }
                    val ready =
                        if (poster == null || poster == item.posterUrl) item
                        else {
                            Metadata.rememberPoster(item.url, poster)
                            item.copy(
                                posterUrl = poster,
                                posterHeaders = resolvedPosterHeaders(poster, item.url, headers),
                            )
                        }
                    if (index < PRIORITY_CARDS) ImagePrefetch.warm(listOf(ready), priority = true)
                    ready
                }
            }
            .awaitAll()
    }

    private data class Review(
        val allowed: Boolean,
        val detail: LoadResponse?,
        val title: String? = detail?.name,
        val poster: String? = null,
    )

    private val reviews =
        java.util.Collections.synchronizedMap(
            BoundedMap<CardKey, Pair<Long, Review>>(REVIEW_CACHE_SIZE)
        )
    private val homeReviews =
        java.util.Collections.synchronizedMap(
            BoundedMap<CardKey, Pair<Long, Review>>(REVIEW_CACHE_SIZE)
        )
    private val reviewPermits =
        Semaphore(
            when {
                providerId == "TubeBDSM" || providerId == "NoodleMagazine" -> MAX_REVIEW_SLOTS
                providerId in higherReviewConcurrency -> HIGH_REVIEW_SLOTS
                providerId == "Ebalka" -> STANDARD_REVIEW_SLOTS
                requiresSearchReview || requiresListingReview -> STANDARD_REVIEW_SLOTS
                else -> DEFAULT_REVIEW_SLOTS
            }
        )

    private fun savedReview(url: String, maxAgeNanos: Long = 300_000_000_000L): Review? =
        reviews[CardKey(videoKey(url), contentFilterEnabled)]
            ?.takeIf { System.nanoTime() - it.first < maxAgeNanos }
            ?.second

    private val homeReviewPermits = Semaphore(HOME_REVIEW_SLOTS)

    private fun remainingMillis(deadline: Long) = (deadline - System.nanoTime()) / NS_PER_MS

    private suspend fun review(
        card: SearchResponse,
        deadline: Long,
        maxAgeNanos: Long = 300_000_000_000L,
        home: Boolean = false,
    ): Review? {
        val key = CardKey(videoKey(card.url), contentFilterEnabled)
        fun cached() =
            savedReview(card.url, maxAgeNanos)
                ?: if (home) {
                    homeReviews[key]?.takeIf { System.nanoTime() - it.first < maxAgeNanos }?.second
                } else null
        cached()?.let {
            return it
        }
        val result =
            RequestLimits.optional(remainingMillis(deadline)) {
                val permits = if (home && quickHomepage) homeReviewPermits else reviewPermits
                permits.withPermit {
                    cached()?.let {
                        return@withPermit it
                    }
                    val budget = minOf(CARD_REVIEW_MS, remainingMillis(deadline))
                    RequestLimits.optional(budget) {
                        try {
                            val reader = searchMetadataSource
                            if (reader != null) {
                                val meta =
                                    if (home && reader is RussianProvider) {
                                        val original =
                                            if (providerId == "TubeBDSM") {
                                                Metadata.tubeOutboundDestination(card.url)
                                                    ?.takeIf { it.isHttps }
                                                    ?.toString()
                                            } else null
                                        reader.homeMetadata(original ?: card.url)
                                    } else if (!home)
                                        aggregateCatalogue {
                                            val destination =
                                                if (providerId == "TubeBDSM") {
                                                    Metadata.tubeOutboundDestination(card.url)
                                                        ?.takeIf { it.isHttps }
                                                        ?.toString()
                                                } else null
                                            reader.searchMetadata(destination ?: card.url)
                                        }
                                    else reader.searchMetadata(card.url)
                                val poster =
                                    if (providerId == "TubeBDSM") {
                                        val destination =
                                            Metadata.tubeOutboundDestination(card.url)?.toString()
                                                ?: card.url
                                        AggregatorPages.analdinCover(destination, meta.poster)
                                    } else null
                                Review(
                                    accepts(
                                        meta.title,
                                        meta.tags + Metadata.cardTags(card.url),
                                        meta.description,
                                    ),
                                    null,
                                    meta.title,
                                    poster,
                                )
                            } else {
                                val detail = source.load(card.url) ?: return@optional null
                                Review(
                                    accepts(
                                        detail.name,
                                        detail.tags.orEmpty() + Metadata.cardTags(card.url),
                                        detail.plot,
                                    ),
                                    detail,
                                )
                            }
                        } catch (e: ErrorLoadingException) {
                            if (excludedDetails.containsMatchIn(e.message.orEmpty()))
                                Review(false, null)
                            else null
                        }
                    }
                }
            } ?: return null
        // A homepage check can approve local metadata when its partner does not answer.
        val cache = if (home && result.allowed) homeReviews else reviews
        if (key.filtered == contentFilterEnabled) cache[key] = System.nanoTime() to result
        return result
    }

    private val excludedDetails =
        Regex(
            "(?iu)hidden by category filter|скрыто фильтром|приватн|private video|видео удалено или недоступно"
        )

    private suspend fun reviewedCards(
        items: List<SearchResponse>,
        deadline: Long,
        early: Map<String, Deferred<Review?>> = emptyMap(),
        returnAfter: Int = Int.MAX_VALUE,
        home: Boolean = false,
    ): List<SearchResponse> = coroutineScope {
        suspend fun checked(card: SearchResponse): SearchResponse? {
            val prechecked =
                early[videoKey(card.url)]?.let { task ->
                    RequestLimits.optional(remainingMillis(deadline)) { task.await() }
                }
            val approved =
                (prechecked ?: review(card, deadline, home = home))?.takeIf { it.allowed }
                    ?: return null
            val full =
                approved.title?.let {
                    Metadata.title(
                        card.url,
                        listOf(it),
                        language = titleLanguage,
                        fromDetail = true,
                    )
                } ?: card.name
            if (card !is MovieSearchResponse) return card
            val poster = approved.poster ?: return card.copy(name = full)
            val referer = Metadata.tubeOutboundDestination(card.url)?.toString() ?: card.url
            return card.copy(
                name = full,
                posterUrl = poster,
                posterHeaders = Network.imageHeaders(poster, referer),
            )
        }

        if (items.size <= returnAfter)
            return@coroutineScope items
                .map { card -> async { checked(card) } }
                .awaitAll()
                .filterNotNull()

        val completed = Channel<Pair<Int, SearchResponse?>>(items.size)
        val checks =
            items.mapIndexed { index, card -> launch { completed.send(index to checked(card)) } }
        val accepted = sortedMapOf<Int, SearchResponse>()
        var remaining = items.size
        suspend fun collect() {
            val (index, card) = completed.receive()
            if (card != null) accepted[index] = card
            remaining--
        }
        try {
            while (remaining > 0 && accepted.size < returnAfter) collect()
            withTimeoutOrNull(DRAIN_MS) { while (remaining > 0) collect() }
            accepted.values.toList()
        } finally {
            checks.forEach { it.cancel() }
        }
    }

    private suspend fun previewSearch(
        items: List<SearchResponse>,
        deadline: Long,
        early: Map<String, Deferred<Review?>>,
    ): List<SearchResponse> {
        val accepted = mutableListOf<SearchResponse>()
        var cursor = 0
        while (
            accepted.size < SEARCH_REVIEW_LIMIT &&
                cursor < items.size &&
                remainingMillis(deadline) > 0
        ) {
            val end = minOf(items.size, cursor + SEARCH_REVIEW_LIMIT - accepted.size)
            val candidates = items.subList(cursor, end)
            val checked = reviewedCards(candidates, deadline, early)
            if (remainingMillis(deadline) <= 0) {
                // A slow secondary metadata request cannot erase otherwise valid listing results.
                val byKey = checked.associateBy(::searchKey)
                accepted +=
                    candidates.mapNotNull {
                        byKey[searchKey(it)] ?: it.takeIf { isListable(it.url) }
                    }
            } else accepted += checked
            cursor = end
        }
        return accepted + items.drop(cursor).filter { isListable(it.url) }
    }

    private suspend fun prepareSearch(
        items: List<SearchResponse>,
        deadline: Long,
        reviewRank: Map<String, Int>,
        early: Map<String, Deferred<Review?>>,
        firstPage: Boolean,
    ): List<SearchResponse> = coroutineScope {
        val normalized =
            items
                .filter { isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url)) }
                .map { normalizeCard(it) }
        ImagePrefetch.warm(normalized, priority = true)
        val reviewed =
            withContext(Network.CacheDetail) {
                if (!requiresSearchReview) previewSearch(normalized, deadline, early)
                else {
                    // Share detail checks across languages and return the verified cards in site
                    // order.
                    val queue =
                        if (reviewRank.isEmpty()) normalized
                        else normalized.sortedBy { reviewRank[searchKey(it)] ?: Int.MAX_VALUE }
                    val target =
                        when {
                            !firstPage || providerId == null -> Int.MAX_VALUE
                            providerId == "BdsmPorn" -> BDSMPORN_FIRST_PAGE_REVIEW_TARGET
                            providerId == "TubeBDSM" -> TUBE_BATCH
                            else -> DEFAULT_BATCH
                        }
                    val accepted =
                        reviewedCards(queue, deadline, early, returnAfter = target)
                            .associateBy(::searchKey)
                    normalized.mapNotNull { accepted[searchKey(it)] }
                }
            }
        distinctListings(reviewed)
            .map { card ->
                async {
                    if (card !is MovieSearchResponse || !Metadata.isTruncatedTitle(card.name))
                        return@async card
                    val title =
                        RequestLimits.optional(remainingMillis(deadline)) {
                            expandTitle(card, deadline)
                        }
                    if (title == null) card
                    else if (!accepts(title, Metadata.cardTags(card.url))) null
                    else
                        card.copy(
                            name =
                                Metadata.title(
                                    card.url,
                                    listOf(title),
                                    language = titleLanguage,
                                    fromDetail = true,
                                )
                        )
                }
            }
            .awaitAll()
            .filterNotNull()
    }

    private val randomHome = RandomHome(::searchKey, ::listingKeys)

    private data class HomeKey(
        val origin: String,
        val request: MainPageRequest,
        val filtered: Boolean,
    )

    private data class CachedHome(val storedAt: Long, val response: HomePageResponse)

    private val recentHome =
        java.util.Collections.synchronizedMap(BoundedMap<HomeKey, CachedHome>(HOME_CACHE_SIZE))

    private suspend fun reviewHomeRow(cards: List<SearchResponse>): List<SearchResponse> =
        withContext(Network.CacheDetail) {
            if (providerId in setOf("RoughXXXTube", "TubeBDSM", "TubeSafari", "Perdol")) {
                return@withContext homeRowReviewSlots.withPermit {
                    val deadline = System.nanoTime() + HOME_CHECK_NS
                    val accepted = mutableListOf<SearchResponse>()
                    for (batch in cards.take(HOME_CANDIDATES).chunked(HOME_BATCH)) {
                        if (accepted.size >= HOME_MINIMUM || remainingMillis(deadline) <= 0) break
                        accepted +=
                            Network.catalogue { reviewedCards(batch, deadline, home = true) }
                    }
                    accepted
                }
            }
            if (homeListingPriority) {
                val deadline = System.nanoTime() + HOME_CHECK_NS
                for (batch in cards.take(HOME_SAMPLE).chunked(2)) {
                    if (remainingMillis(deadline) <= 0) break
                    val verified = reviewedCards(batch, deadline, returnAfter = 1, home = true)
                    if (verified.isNotEmpty()) return@withContext verified
                }
                return@withContext emptyList()
            }
            val deadline = System.nanoTime() + HOME_REVIEW_BUDGET_MS * NS_PER_MS
            val accepted = mutableListOf<SearchResponse>()
            // Let other rows reach the review queue before checking a long tail of cards here.
            for (batch in cards.take(HOME_SAMPLE).chunked(HOME_REVIEW_BATCH_SIZE)) {
                if (accepted.size >= HOME_REVIEW_BATCH_SIZE || remainingMillis(deadline) <= 0) break
                accepted += Network.catalogue { reviewedCards(batch, deadline, home = true) }
            }
            accepted
        }

    private suspend fun browseHome(page: Int, request: MainPageRequest): HomePageResponse {
        val key = HomeKey(mainUrl, request, contentFilterEnabled)
        val cached = if (page == 1) recentHome[key] else null
        fun cachedRows(maxAge: Long): HomePageResponse? =
            cached
                ?.takeIf {
                    System.nanoTime() - it.storedAt < maxAge &&
                        it.response.items.all { row ->
                            row.list.all { card ->
                                isListable(card.url) &&
                                    accepts(card.name, Metadata.cardTags(card.url))
                            }
                        }
                }
                ?.response
                ?.let { response ->
                    if (source is NoodlePosterSource)
                        newHomePageResponse(
                            response.items.map {
                                it.copy(list = it.list.map(::cachedSearchPoster))
                            },
                            response.hasNext,
                        )
                    else response
                }
        cachedRows(HOME_RESPONSE_CACHE_AGE_NANOS)?.let {
            return it
        }
        fun recoverRow(): HomePageResponse {
            val recent =
                if (providerId == "Perdol") cachedRows(PERDOL_HOME_RECOVERY_AGE_NANOS) else null
            return newHomePageResponse(recent?.items.orEmpty(), false)
        }
        suspend fun fetch() =
            randomHome.page(
                page,
                request,
                alreadyRandom = homeListingPriority,
                lookAheadMillis = 0,
            ) { number ->
                Network.catalogue {
                    val query = HomeCatalogue.query(request.data)
                    if (query == null) source.getMainPage(number, request)
                    else
                        source.search(query, number)?.let {
                            newHomePageResponse(request.name, it.items, it.hasNext)
                        }
                }
            }
        val result =
            if (homeListingPriority) {
                homeListingSlots.withPermit {
                    val listingBudget =
                        if (providerId == "TubeBDSM") TUBE_QUEUE_MS
                        else HOME_QUEUED_LISTING_BUDGET_MS
                    RequestLimits.optional(listingBudget) { fetch() }
                        ?: if (providerId == "Perdol" && page == 1)
                            RequestLimits.optional(FETCH_MS) { fetch() }
                        else null
                }
            } else RequestLimits.optional(HOME_LISTING_BUDGET_MS) { fetch() }
        if (result == null) return recoverRow()

        val rows = coroutineScope {
            result.items
                .map { row ->
                    async {
                        val visible = cards(row.list, expandTitles = false, warmPosters = false)
                        val checked = if (requiresListingReview) reviewHomeRow(visible) else visible
                        val leading = checked.take(PRIORITY_CARDS)
                        val featured =
                            if (providerId == "Strip2") {
                                SearchPosters.prepare(
                                    leading.map(::cachedSearchPoster),
                                    System.nanoTime() + COVER_NS,
                                    ::repairSearchPoster,
                                    ::queuePoster,
                                    preserveOrder = true,
                                )
                            } else {
                                ImagePrefetch.warm(leading, priority = true)
                                if (source is PosterSource) {
                                    leading
                                        .filterIsInstance<MovieSearchResponse>()
                                        .filter { it.posterUrl.isNullOrBlank() }
                                        .forEach(::queuePoster)
                                }
                                leading
                            }
                        row.copy(list = featured + checked.drop(leading.size))
                    }
                }
                .awaitAll()
                .filter { it.list.isNotEmpty() }
        }
        if (rows.isEmpty()) return recoverRow()
        val response = newHomePageResponse(rows, result.hasNext)
        if (page == 1 && rows.isNotEmpty() && key.filtered == contentFilterEnabled) {
            recentHome[key] = CachedHome(System.nanoTime(), response)
        }
        return response
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        RequestLimits.required("Главная", LISTING_TIMEOUT_MS) {
            if (source is OfflineCatalogue) {
                return@required source.getMainPage(page, request)
                    ?: newHomePageResponse(emptyList(), false)
            }
            if (quickHomepage) return@required browseHome(page, request)
            val deadline = System.nanoTime() + LISTING_TIMEOUT_MS * NS_PER_MS
            val fastDomashka = providerId == "Domashka"
            val fastHome = fastDomashka || (source as? NoodlePosterSource)?.fastHomeCovers == true
            val fastReview = providerId == "TubeSafari" || providerId == "HurtSex"
            val lookAhead =
                if (fastReview || fastDomashka || providerId == "Strip2") 0L else HOME_LOOKAHEAD_MS
            val result =
                randomHome.page(page, request, providerId == "NoodleMagazine", lookAhead) { number
                    ->
                    if (fastReview || fastDomashka)
                        Network.catalogue { source.getMainPage(number, request) }
                    else source.getMainPage(number, request)
                } ?: return@required newHomePageResponse(emptyList(), false)
            val rows = coroutineScope {
                result.items
                    .map { row ->
                        async {
                            if (fastHome) {
                                val catalogue =
                                    row.list
                                        .filter {
                                            isListable(it.url) &&
                                                accepts(it.name, Metadata.cardTags(it.url))
                                        }
                                        .map { normalizeCard(it) }
                                val ready = fastHomeCards(catalogue)
                                ImagePrefetch.warm(ready, priority = true)
                                return@async row.copy(list = ready)
                            }
                            val visible =
                                cards(
                                    row.list,
                                    expandTitles = !requiresListingReview,
                                    warmPosters = !fastReview,
                                )
                            val checked =
                                if (requiresListingReview) {
                                    val reviewDeadline = deadline - HOME_RESERVE_NS
                                    when (providerId) {
                                        "TubeSafari",
                                        "HurtSex" ->
                                            withContext(Network.CacheDetail) {
                                                reviewedCards(
                                                    visible.take(LARGE_ROW_SIZE),
                                                    reviewDeadline,
                                                    returnAfter = 6,
                                                    home = true,
                                                )
                                            }
                                        "PornVideos",
                                        "RoughXXXTube",
                                        "Strip2" ->
                                            reviewedCards(
                                                visible.take(ROW_SIZE),
                                                reviewDeadline,
                                                returnAfter = 6,
                                            )
                                        else -> reviewedCards(visible, reviewDeadline)
                                    }
                                } else visible
                            prefetchCards(checked)
                            ImagePrefetch.warm(checked, priority = true)
                            row.copy(
                                list =
                                    withResolvedPosters(
                                        checked,
                                        home = true,
                                        missingOnly = fastReview,
                                    )
                            )
                        }
                    }
                    .awaitAll()
            }
            val listed = rows.flatMap { it.list }
            ImagePrefetch.warm(listed.drop(PRIORITY_CARDS))
            val visibleRows =
                if (providerId == "TubeSafari") rows.filter { it.list.isNotEmpty() } else rows
            prefetchCards(listed)
            newHomePageResponse(visibleRows, result.hasNext)
        }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query, 1).items

    private data class FirstSearchBatch(
        val response: SearchResponseList,
        val complete: Boolean = true,
    )

    private data class CompletedFirstSearch(
        val response: SearchResponseList,
        val history: SearchHistory,
    )

    private val searchCompletion = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class SearchCandidates(
        val cards: List<SearchResponse>,
        val reviewRank: Map<String, Int>,
        val categoryKeys: Set<String>,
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
        @Volatile var reuseFirstUntil = System.nanoTime() + LISTING_TIMEOUT_MS * NS_PER_MS
        val pages = SearchPageWindow<SavedSearchPage>()
        val firstSeenAt = mutableMapOf<String, Int>()
        var latestPage = 0
        var reviewRank: Map<String, Int> = emptyMap()
        var categoryKeys: Set<String> = emptySet()
        @Volatile var pendingFirst: Deferred<CompletedFirstSearch>? = null
        var taxonomy: List<Section>? = null
        val taxonomyEnds = mutableMapOf<String, Int>()
        val aliasEnds = mutableMapOf<String, Int>()
    }

    private data class SearchCacheKey(val query: String, val filtered: Boolean)

    private val searchHistory = BoundedMap<SearchCacheKey, SearchHistory>(SEARCH_HISTORY_SIZE)

    private fun searchKey(card: SearchResponse): String =
        if (source is NoodlePosterSource && (source as? SearchPolicy)?.translateQueries == true)
            NoodleCatalogue.identity(card.url)
        else Metadata.streakReuploadKey(card.url) ?: Metadata.catalogueKey(providerId, card.url)

    private fun listingKeys(card: SearchResponse): Set<String> =
        when {
            source is NoodlePosterSource -> NoodleCatalogue.keys(card.url)
            else -> Metadata.catalogueKeys(providerId, card.url) + searchKey(card)
        }

    private fun distinctListings(cards: List<SearchResponse>): List<SearchResponse> {
        if (source is NoodlePosterSource) return NoodleCatalogue.distinct(cards)
        val seen = hashSetOf<String>()
        return cards.filter { card ->
            val keys = listingKeys(card)
            val duplicate = keys.any(seen::contains)
            seen.addAll(keys)
            !duplicate
        }
    }

    private suspend fun upstreamSearch(
        query: String,
        page: Int,
        history: SearchHistory,
        forms: List<String>,
        companion: Deferred<String?>,
        onListing: (SearchResponseList, Boolean) -> Unit,
    ): SearchResponseList {
        data class Batch(
            val term: String,
            val response: SearchResponseList?,
            val error: Exception? = null,
        )
        suspend fun branch(term: String): Batch =
            try {
                val response = aggregateCatalogue { source.search(term, page) }
                if (response != null) {
                    onListing(response, term == query)
                    val first =
                        response.items
                            .asSequence()
                            .filter {
                                isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url))
                            }
                            .take(SEARCH_SAMPLE)
                            .map { normalizeCard(it, title = it.name) }
                            .toList()
                    ImagePrefetch.warm(first, priority = true)
                }
                Batch(term, response)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Batch(term, null, e)
            }
        val translatedBudget =
            if (providerId == "TubeSafari" || providerId == "RoughXXXTube") EXTENDED_REVIEW_MS
            else DEFAULT_REVIEW_MS
        val batches = coroutineScope {
            if (forms.isEmpty()) {
                val reviewStart = System.nanoTime() + REVIEW_START_NS
                val original = async { branch(query) }
                val translated = async {
                    companion
                        .await()
                        ?.takeIf { page <= (history.aliasEnds[it] ?: Int.MAX_VALUE) }
                        ?.let { RequestLimits.optional(translatedBudget) { branch(it) } }
                }
                val originalFirst = select {
                    original.onAwait { true }
                    translated.onAwait { false }
                }
                val first = if (originalFirst) original.await() else translated.await()
                val other = if (originalFirst) translated else original
                val second =
                    if (
                        requiresSearchReview &&
                            !first?.response?.items.isNullOrEmpty() &&
                            !other.isCompleted
                    ) {
                        // Keep enough of the request deadline to validate the results already
                        // received.
                        withTimeoutOrNull(remainingMillis(reviewStart)) { other.await() }
                            .also { other.cancel() }
                    } else other.await()
                listOfNotNull(if (originalFirst) second else first).forEach { batch ->
                    if (batch.response?.hasNext == false) history.aliasEnds[batch.term] = page
                }
                if (originalFirst) listOfNotNull(first, second) else listOfNotNull(second, first)
            } else {
                val terms =
                    listOf(query) +
                        forms.filterNot { it.equals(Metadata.clean(query), ignoreCase = true) }
                val replies =
                    terms
                        .filter { page <= (history.aliasEnds[it] ?: Int.MAX_VALUE) }
                        .map { term ->
                            async {
                                term to
                                    if (term == query) branch(term)
                                    else RequestLimits.optional(translatedBudget) { branch(term) }
                            }
                        }
                        .awaitAll()
                for ((term, batch) in replies) {
                    if (batch?.response?.hasNext == false) history.aliasEnds[term] = page
                }
                replies.mapNotNull { it.second }
            }
        }
        val translatedTerm =
            if (
                providerId == "ProstoPorno" && forms.isEmpty() && Translation.target(query) == "ru"
            ) {
                batches
                    .firstOrNull { it.term != query && !it.response?.items.isNullOrEmpty() }
                    ?.term
            } else null
        val orderedBatches =
            if (preferRussianSearch) batches.sortedBy { !russianLetters.containsMatchIn(it.term) }
            else batches
        val responses =
            orderedBatches.mapNotNull { batch ->
                val response = batch.response ?: return@mapNotNull null
                if (translatedTerm == null || batch.term != query || response.items.size !in 1..2)
                    return@mapNotNull response
                // A weak English result can be unrelated even when the translated search finds real
                // matches.
                val matching =
                    response.items.filter { card ->
                        val text =
                            (listOf(card.name) + Metadata.cardTags(card.url)).joinToString(" ")
                        SearchListingEvidence.matchesTitle(text, query) ||
                            SearchListingEvidence.matchesTitle(text, translatedTerm)
                    }
                newSearchResponseList(matching, response.hasNext)
            }
        history.reviewRank =
            if (requiresSearchReview && responses.count { it.items.isNotEmpty() } > 1) {
                buildMap {
                    for (response in responses) response.items.forEachIndexed { index, card ->
                        val key = searchKey(card)
                        put(key, minOf(get(key) ?: Int.MAX_VALUE, index))
                    }
                }
            } else emptyMap()
        if (
            responses.isEmpty() ||
                providerId == "BdsmPorn" && responses.none { it.items.isNotEmpty() }
        ) {
            batches.firstNotNullOfOrNull { it.error }?.let { throw it }
        }
        return newSearchResponseList(responses.flatMap { it.items }, responses.any { it.hasNext })
    }

    private suspend fun taxonomyResults(
        terms: Set<String>,
        page: Int,
        history: SearchHistory,
        aliases: Set<String>,
        redirected: List<Section> = emptyList(),
        discoverMore: Boolean = false,
    ): List<SearchResponseList> = coroutineScope {
        if (terms.isEmpty()) return@coroutineScope emptyList()
        val native = source as? RussianProvider
        fun pending(sections: List<Section>) =
            sections
                .filter { page <= (history.taxonomyEnds[it.path] ?: Int.MAX_VALUE) }
                .map { section ->
                    async {
                        val response =
                            RequestLimits.optional(TAXONOMY_PAGE_TIMEOUT_MS) {
                                if (native != null)
                                    aggregateCatalogue { native.taxonomySearch(section, page) }
                                else {
                                    (source as? NoodlePosterSource)?.searchCategoryPage(
                                        section.path,
                                        page,
                                    )
                                        ?: source
                                            .getMainPage(
                                                page,
                                                MainPageRequest(section.name, section.path, false),
                                            )
                                            ?.let { home ->
                                                newSearchResponseList(
                                                    home.items.flatMap { it.list },
                                                    home.hasNext,
                                                )
                                            }
                                }
                            }
                        section to response
                    }
                }

        fun sectionKey(section: Section): String =
            absolute(mainUrl, section.path)?.substringBefore('#')?.trimEnd('/') ?: section.path

        val saved = history.taxonomy
        val tasks =
            if (redirected.isNotEmpty()) {
                val known = saved.orEmpty().mapTo(mutableSetOf(), ::sectionKey)
                val extra = redirected.filter { known.add(sectionKey(it)) }
                history.taxonomy = saved.orEmpty() + extra
                pending(extra)
            } else if (saved != null && !discoverMore) pending(saved)
            else {
                val explicit = native?.spec?.searchSections.orEmpty()
                val eligibleHome =
                    source.mainPage
                        .map { Section(it.name, it.data) }
                        .filter {
                            TaxonomySearch.kind(it.path) != null ||
                                source is NoodlePosterSource && !it.path.startsWith('/') ||
                                aliases.isNotEmpty() &&
                                    native != null &&
                                    TaxonomySearch.matchesPath(it.path, terms, expandGenre = true)
                        }
                val used = saved.orEmpty().mapTo(mutableSetOf(), ::sectionKey)
                val declared =
                    (explicit + eligibleHome).filter {
                        TaxonomySearch.matches(
                            it.name,
                            terms,
                            expandGenre = aliases.isNotEmpty(),
                        ) && used.add(sectionKey(it))
                    }
                val declaredTasks = pending(declared)
                val linked =
                    native
                        ?.let {
                            RequestLimits.optional(
                                if (aliases.isNotEmpty()) ALIAS_MS else QUERY_MS
                            ) {
                                it.taxonomyLinks(terms, allMatches = aliases.isNotEmpty())
                            }
                        }
                        .orEmpty()
                val discovered = linked.filter { used.add(sectionKey(it)) }
                history.taxonomy = saved.orEmpty() + declared + discovered
                declaredTasks + pending(discovered)
            }
        val replies = tasks.awaitAll()
        for ((section, response) in replies) {
            if (response != null && !response.hasNext) history.taxonomyEnds[section.path] = page
        }
        replies.mapNotNull { it.second }
    }

    private suspend fun combinedSearch(
        query: String,
        page: Int,
        history: SearchHistory,
        onListing: (SearchResponseList, Boolean) -> Unit,
    ): SearchResponseList = coroutineScope {
        val bilingual = lang in listOf("ru", "en")
        val originalIsRussian = russianLetters.containsMatchIn(query)
        val aliases =
            if (bilingual)
                Translation.searchAliases(query)
                    .filterNot {
                        preferRussianSearch &&
                            originalIsRussian &&
                            !russianLetters.containsMatchIn(it)
                    }
                    .toSet()
            else emptySet()
        val policy = source as? SearchPolicy
        val russianOnly = policy?.russianTitlesOnly == true
        val translates =
            bilingual &&
                policy?.translateQueries != false &&
                (source as? AdaptedProvider)?.translateQueries != false &&
                (providerId != "XHamster" || originalIsRussian) &&
                !(russianOnly && Translation.target(query) == "en") &&
                !(preferRussianSearch && originalIsRussian)
        val forms =
            aliases
                .ifEmpty {
                    if (translates) Translation.searchForms(query, providerId) else emptySet()
                }
                .filterNot { russianOnly && Translation.target(it) == "ru" }
        val companion = async {
            if (!translates || forms.isNotEmpty()) null
            else if (preferRussianSearch && englishLetters.containsMatchIn(query))
                Translation.text(query, "ru")
            else Translation.translated(query)
        }
        val matches = async {
            try {
                Result.success(upstreamSearch(query, page, history, forms, companion, onListing))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        val originalTerms = (listOf(query) + forms).flatMap(TaxonomySearch::terms).toSet()
        val taxonomy = async { taxonomyResults(originalTerms, page, history, aliases) }
        val search = matches.await()
        val feeds = taxonomy.await().toMutableList()
        val translated = companion.await()
        val translatedTerms = translated?.let(TaxonomySearch::terms).orEmpty() - originalTerms
        if (page == 1 && translatedTerms.isNotEmpty()) {
            feeds += taxonomyResults(translatedTerms, page, history, aliases, discoverMore = true)
        }
        if (page == 1 && source is RussianProvider) {
            val redirected =
                (listOfNotNull(query, translated) + forms).mapNotNull(source::redirectedTaxonomy)
            if (redirected.isNotEmpty()) {
                feeds +=
                    taxonomyResults(
                        originalTerms + translatedTerms,
                        page,
                        history,
                        aliases,
                        redirected,
                    )
            }
        }
        val original =
            if (feeds.any { it.items.isNotEmpty() }) search.getOrNull() else search.getOrThrow()
        val direct = original?.items.orEmpty()
        val categories = feeds.flatMap { it.items }
        history.categoryKeys =
            if (categories.isEmpty()) emptySet()
            else
                categories.mapTo(hashSetOf(), ::searchKey).apply {
                    direct.forEach { remove(searchKey(it)) }
                }
        newSearchResponseList(
            direct + categories,
            original?.hasNext == true || feeds.any { it.hasNext },
        )
    }

    private fun mergeFirstSearch(
        history: SearchHistory,
        completed: CompletedFirstSearch,
    ): SearchResponseList {
        val branch = completed.history
        history.reviewRank = branch.reviewRank
        history.categoryKeys = branch.categoryKeys
        history.taxonomy = branch.taxonomy
        history.taxonomyEnds.putAll(branch.taxonomyEnds)
        history.aliasEnds.putAll(branch.aliasEnds)
        return completed.response
    }

    private suspend fun firstSearchBatch(
        query: String,
        history: SearchHistory,
        onListing: (SearchResponseList, Boolean) -> Unit,
    ): FirstSearchBatch {
        val original = CompletableDeferred<SearchResponseList>()
        val translated = CompletableDeferred<SearchResponseList>()
        val forwardListings = java.util.concurrent.atomic.AtomicBoolean(true)
        val combined =
            searchCompletion.async {
                val branch = SearchHistory()
                val response =
                    RequestLimits.required("Поиск", searchBudgetMs) {
                        combinedSearch(query, 1, branch) { listing, isOriginal ->
                            if (forwardListings.get()) onListing(listing, isOriginal)
                            if (isOriginal) original.complete(listing)
                            else if (listing.items.isNotEmpty()) translated.complete(listing)
                        }
                    }
                CompletedFirstSearch(response, branch)
            }
        var keepRunning = false
        try {
            val mergeBudget =
                when (providerId) {
                    "RoughXXXTube",
                    "TubeBDSM",
                    "TubeSafari" -> SAFARI_MS
                    else -> FIRST_PAGE_MERGE_MS
                }
            withTimeoutOrNull(mergeBudget) { combined.await() }
                ?.let {
                    return FirstSearchBatch(mergeFirstSearch(history, it))
                }

            val (ready, full) =
                select<Pair<SearchResponseList?, CompletedFirstSearch?>> {
                    combined.onAwait { null to it }
                    original.onAwait { it to null }
                }
            if (full != null) return FirstSearchBatch(mergeFirstSearch(history, full))
            val eligible =
                ready
                    ?.items
                    .orEmpty()
                    .asSequence()
                    .filter { isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url)) }
                    .distinctBy(::searchKey)
                    .take(SEARCH_PAGE_MINIMUM)
                    .count()
            val preview =
                when {
                    providerId == "TubeBDSM" && eligible == 0 -> {
                        val (alternative, completed) =
                            select<Pair<SearchResponseList?, CompletedFirstSearch?>> {
                                combined.onAwait { null to it }
                                translated.onAwait { it to null }
                            }
                        if (completed != null)
                            return FirstSearchBatch(mergeFirstSearch(history, completed))
                        checkNotNull(alternative)
                    }
                    providerId != "TubeBDSM" && eligible < SEARCH_PAGE_MINIMUM ->
                        return FirstSearchBatch(mergeFirstSearch(history, combined.await()))
                    else -> checkNotNull(ready)
                }

            history.pendingFirst = combined
            keepRunning = true
            return FirstSearchBatch(preview, complete = false)
        } finally {
            forwardListings.set(false)
            if (!keepRunning) combined.cancel()
        }
    }

    private suspend fun finishFirstSearch(
        history: SearchHistory,
        deadline: Long,
    ): SearchResponseList? {
        val task = history.pendingFirst ?: return null
        val completed = RequestLimits.optional(remainingMillis(deadline)) { task.await() }
        if (completed != null || task.isCompleted) history.pendingFirst = null
        return completed?.let { mergeFirstSearch(history, it) }
    }

    private suspend fun findSearchRecommendations(card: SearchResponse): List<SearchResponse> {
        val native = source as? RussianProvider
        if (native != null) {
            val related =
                RequestLimits.optional(RELATED_MS) {
                        withContext(Network.OpeningDetail + Network.CacheDetail) {
                            native.relatedForSearch(card.url)
                        }
                    }
                    .orEmpty()
            if (related.isNotEmpty()) return related
        }
        cachedCard(CardKey(card.url, contentFilterEnabled))
            ?.recommendations
            ?.takeIf { it.isNotEmpty() }
            ?.let {
                return it
            }
        return RequestLimits.optional(RELATED_DETAIL_MS) {
                load(card.url).recommendations.orEmpty()
            }
            .orEmpty()
    }

    private fun sparseSearchRecommendations(
        matches: List<SearchResponse>,
        related: List<SearchResponse>,
    ): List<SearchResponse> {
        val matched = matches.flatMap(::listingKeys).toSet()
        return distinctListings(related)
            .asSequence()
            .filter {
                isListable(it.url) &&
                    accepts(it.name, Metadata.cardTags(it.url)) &&
                    listingKeys(it).none(matched::contains)
            }
            .toList()
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (page < 1 || !accepts(query, emptyList()))
            return newSearchResponseList(emptyList(), false)
        val cacheKey = SearchCacheKey(Metadata.clean(query), contentFilterEnabled)
        val history =
            synchronized(searchHistory) {
                val previous = searchHistory[cacheKey]
                if (
                    previous != null &&
                        (page != 1 ||
                            previous.pendingFirst != null ||
                            System.nanoTime() < previous.reuseFirstUntil)
                )
                    previous
                else SearchHistory().also { searchHistory[cacheKey] = it }
            }
        val current =
            RequestLimits.required(
                "Поиск",
                searchBudgetMs + maxOf(BDSMPORN_RELATED_RESERVE_MS, searchPosterReserveMs),
            ) {
                history.mutex.withLock {
                    if (page <= history.latestPage && history.pages[page] == null) null
                    else searchPage(query, page, cacheKey, history)
                }
            }
        if (current != null) return current

        // Replay an old page without changing the cursor the active feed uses to scroll forward.
        return RequestLimits.required("Поиск", searchBudgetMs + searchPosterReserveMs) {
            val replay = SearchHistory()
            var result = newSearchResponseList(emptyList(), false)
            for (number in 1..page) {
                result = searchPage(query, number, cacheKey, replay)
                if (number < page && !result.hasNext)
                    return@required newSearchResponseList(emptyList(), false)
            }
            result
        }
    }

    private suspend fun searchPage(
        query: String,
        page: Int,
        cacheKey: SearchCacheKey,
        history: SearchHistory,
    ): SearchResponseList =
        RequestLimits.required(
            "Поиск",
            searchBudgetMs +
                searchPosterReserveMs +
                if (page == 1 && providerId == "BdsmPorn") BDSMPORN_RELATED_RESERVE_MS else 0L,
        ) {
            val started = System.nanoTime()
            val listingDeadline = started + searchBudgetMs * NS_PER_MS
            val firstPageTarget = started + FIRST_PAGE_TARGET_MS * NS_PER_MS
            val sparseBDSM = page == 1 && providerId == "BdsmPorn"
            val firstPage = page == 1
            val relatedDeadline = listingDeadline + BDSMPORN_RELATED_RESERVE_MS * NS_PER_MS
            val minimum = if (sparseBDSM) BDSMPORN_FIRST_PAGE_MINIMUM else SEARCH_PAGE_MINIMUM
            val quickFirstPage =
                page == 1 &&
                    providerId in slowFirstPageSources &&
                    !(preferRussianSearch &&
                        !russianLetters.containsMatchIn(query) &&
                        englishLetters.containsMatchIn(query))
            run pageOutput@{
                val refreshedFirst =
                    if (
                        page == 1 &&
                            history.pendingFirst?.isCompleted == true &&
                            history.latestPage < 2
                    ) {
                        finishFirstSearch(history, listingDeadline)?.also {
                            history.pages.clearFirst()
                            history.firstSeenAt.clear()
                        }
                    } else null
                history.pages[page]?.let {
                    val saved = it.response
                    val fresh =
                        distinctListings(
                                saved.items.filter { card ->
                                    isListable(card.url) &&
                                        accepts(card.name, Metadata.cardTags(card.url))
                                }
                            )
                            .map(::cachedSearchPoster)
                    val visible =
                        when {
                            preferRussianSearch -> prepareNoodleSearchPosters(fresh)
                            page == 1 &&
                                (fresh.size != saved.items.size ||
                                    fresh.take(SEARCH_POSTER_COUNT).any {
                                        !SearchPosters.confirmed(it)
                                    }) ->
                                SearchPosters.prepare(
                                    fresh,
                                    listingDeadline,
                                    ::repairSearchPoster,
                                    ::queueHomePoster,
                                    coverBudgetMs =
                                        if (source is NoodlePosterSource) 6_200L else null,
                                )
                            else -> fresh.also { ImagePrefetch.warm(it, priority = true) }
                        }
                    prefetchCards(visible)
                    val response = newSearchResponseList(visible, saved.hasNext)
                    if (preferRussianSearch) history.pages[page] = it.copy(response = response)
                    return@pageOutput response
                }
                // CloudStream normally calls consecutive pages. Independently requested pages
                // retain
                // the provider's existing numeric cursor behavior.
                val previous = history.pages[page - 1]
                var nextSourcePage = previous?.nextSourcePage ?: page
                var canFetch = previous?.canFetch ?: true
                var pending = previous?.pending
                val seen =
                    history.firstSeenAt
                        .asSequence()
                        .filter { it.value < page }
                        .mapTo(hashSetOf()) { it.key }
                val cards = mutableListOf<SearchResponse>()
                val previousCards =
                    if (providerId == "HcBDSMX") previous?.response?.items.orEmpty()
                    else emptyList()
                val categories = hashSetOf<String>()
                var limit = MAX_UPSTREAM_PAGES_PER_EXPANSION
                var deadline: Long? = null
                var sparseDeadline: Long? = null
                var extraDeadline: Long? = null
                var fetchedExtraPage = false
                var completeBatch = true
                var completedFirst = refreshedFirst
                var useFastBudget = quickFirstPage
                val early = ConcurrentHashMap<String, Deferred<Review?>>()
                val searchScope = CoroutineScope(coroutineContext)
                var firstPhotos: Job? = null
                val similarTasks = mutableMapOf<String, Deferred<List<SearchResponse>>>()
                fun startSimilar(cards: List<SearchResponse>) {
                    for (card in cards) similarTasks.getOrPut(searchKey(card)) {
                        searchScope.async { findSearchRecommendations(card) }
                    }
                }

                fun prepareLeadingCards(response: SearchResponseList, isOriginal: Boolean) {
                    val items = response.items
                    if (
                        page != 1 ||
                            providerId == null ||
                            quickFirstPage && !requiresSearchReview && !isOriginal
                    )
                        return
                    val earlyDeadline =
                        minOf(
                            listingDeadline - LISTING_RESERVE_NS,
                            System.nanoTime() + INITIAL_REVIEW_NS,
                        )
                    val visible =
                        items
                            .asSequence()
                            .filter {
                                isListable(it.url) && accepts(it.name, Metadata.cardTags(it.url))
                            }
                            .distinctBy(::searchKey)
                            .take(SEARCH_REVIEW_LIMIT)
                            .toList()
                    synchronized(early) {
                        if (!preferRussianSearch && visible.isNotEmpty() && firstPhotos == null) {
                            firstPhotos =
                                searchScope.launch {
                                    SearchPosters.precheck(
                                        visible.take(SEARCH_POSTER_COUNT).map { normalizeCard(it) }
                                    )
                                }
                        }
                        for (card in visible) {
                            if (early.size >= SEARCH_REVIEW_LIMIT) break
                            early.computeIfAbsent(videoKey(card.url)) {
                                searchScope.async(Network.CacheDetail) {
                                    review(card, earlyDeadline)
                                }
                            }
                        }
                    }
                }

                while (cards.size < SEARCH_PAGE_SIZE * BUFFER_PAGES) {
                    val followUp =
                        when {
                            extraDeadline != null -> extraDeadline
                            sparseBDSM && cards.size in 1 until minimum ->
                                sparseDeadline
                                    ?: minOf(
                                            listingDeadline - SPARSE_RESERVE_NS,
                                            System.nanoTime() +
                                                BDSMPORN_SPARSE_BUDGET_MS * NS_PER_MS,
                                        )
                                        .also { sparseDeadline = it }
                            firstPage && cards.size < minimum && deadline != null ->
                                sparseDeadline
                                    ?: minOf(
                                            listingDeadline - RECHECK_RESERVE_NS,
                                            maxOf(System.nanoTime(), deadline) +
                                                SPARSE_SEARCH_RECHECK_MS * NS_PER_MS,
                                        )
                                        .also { sparseDeadline = it }
                            else -> null
                        }
                    val candidates: SearchCandidates
                    val buffered = pending != null
                    if (pending != null) candidates = pending
                    else {
                        if (
                            !canFetch ||
                                if (extraDeadline != null)
                                    fetchedExtraPage || cards.size >= SEARCH_PAGE_SIZE * 2
                                else limit <= 0
                        )
                            break
                        history.reviewRank = emptyMap()
                        history.categoryKeys = emptySet()
                        val first =
                            if (nextSourcePage == 1) {
                                val continuation =
                                    completedFirst
                                        ?: finishFirstSearch(
                                            history,
                                            listingDeadline - LISTING_RESERVE_NS,
                                        )
                                completedFirst = null
                                when {
                                    continuation != null -> FirstSearchBatch(continuation)
                                    useFastBudget && deadline == null ->
                                        firstSearchBatch(query, history, ::prepareLeadingCards)
                                    else -> null
                                }
                            } else null
                        val fetchDeadline = followUp ?: deadline
                        val result =
                            first?.response
                                ?: if (fetchDeadline == null) {
                                    combinedSearch(
                                        query,
                                        nextSourcePage,
                                        history,
                                        ::prepareLeadingCards,
                                    )
                                } else
                                    RequestLimits.optional(remainingMillis(fetchDeadline)) {
                                        combinedSearch(
                                            query,
                                            nextSourcePage,
                                            history,
                                            ::prepareLeadingCards,
                                        )
                                    }
                        if (result == null) break
                        if (extraDeadline != null) fetchedExtraPage = true
                        completeBatch = first?.complete != false
                        canFetch = !completeBatch || result.hasNext
                        if (completeBatch) nextSourcePage++
                        limit--
                        candidates =
                            SearchCandidates(
                                distinctListings(result.items),
                                history.reviewRank,
                                history.categoryKeys,
                            )
                    }
                    val budget =
                        if (requiresSearchReview) REQUIRED_SEARCH_REVIEW_BUDGET_MS
                        else SEARCH_REVIEW_BUDGET_MS
                    val reviewDeadline =
                        followUp
                            ?: deadline
                            ?: minOf(
                                    listingDeadline - LISTING_RESERVE_NS,
                                    System.nanoTime() + budget * NS_PER_MS,
                                )
                                .also { deadline = it }
                    val available =
                        candidates.cards.filter {
                            listingKeys(it).none(seen::contains) &&
                                isListable(it.url) &&
                                accepts(it.name, Metadata.cardTags(it.url))
                        }
                    val capacity =
                        when {
                            preferRussianSearch -> NOODLE_SEARCH_PAGE_SIZE
                            extraDeadline == null -> SEARCH_PAGE_SIZE
                            buffered -> SEARCH_PAGE_SIZE * BUFFER_PAGES
                            else -> SEARCH_PAGE_SIZE * 2
                        }
                    val count = capacity - cards.size
                    val batch = available.take(count)
                    if (providerId == "HcBDSMX") {
                        val possible =
                            (batch + cards + previousCards).distinctBy { videoKey(it.url) }
                        val repeated =
                            possible
                                .mapNotNull { Metadata.titleIdentity(it.name) }
                                .groupingBy { it }
                                .eachCount()
                        val candidates =
                            possible
                                .filter {
                                    val occurrences =
                                        Metadata.titleIdentity(it.name)?.let(repeated::get) ?: 0
                                    !Metadata.hcHasDuration(it.url) && occurrences > 1
                                }
                                .take(RECHECK_LIMIT)
                        if (candidates.isNotEmpty()) {
                            withTimeoutOrNull(minOf(RECHECK_MS, remainingMillis(reviewDeadline))) {
                                candidates
                                    .map { card -> async { review(card, reviewDeadline) } }
                                    .awaitAll()
                            }
                            previousCards.flatMapTo(seen, ::listingKeys)
                            cards.flatMapTo(seen, ::listingKeys)
                        }
                    }
                    val freshBatch =
                        distinctListings(batch.filter { listingKeys(it).none(seen::contains) })
                    val fastDeadline =
                        if (useFastBudget && providerId == "TubeBDSM" && freshBatch.isNotEmpty()) {
                            minOf(reviewDeadline, System.nanoTime() + RECHECK_NS)
                        } else if (useFastBudget && batch.size >= SEARCH_PAGE_MINIMUM) {
                            minOf(
                                reviewDeadline,
                                maxOf(
                                    System.nanoTime() + EXTRA_NS,
                                    firstPageTarget - FIRST_PAGE_MARGIN_NS,
                                ),
                            )
                        } else reviewDeadline
                    var checked =
                        prepareSearch(
                            freshBatch,
                            fastDeadline,
                            candidates.reviewRank,
                            early,
                            firstPage = page == 1 && extraDeadline == null,
                        )
                    if (
                        (checked.isEmpty() ||
                            providerId != "TubeBDSM" &&
                                firstPage &&
                                checked.size < SEARCH_PAGE_MINIMUM) && fastDeadline < reviewDeadline
                    ) {
                        useFastBudget = false
                        checked =
                            prepareSearch(
                                freshBatch,
                                reviewDeadline,
                                candidates.reviewRank,
                                early,
                                firstPage = true,
                            )
                    }
                    if (
                        !completeBatch &&
                            (checked.isEmpty() ||
                                providerId != "TubeBDSM" && cards.size + checked.size < minimum)
                    ) {
                        useFastBudget = false
                        if (checked.isEmpty()) deadline = null
                        cards += checked
                        checked.forEach { seen.addAll(listingKeys(it)) }
                        limit++
                        continue
                    }
                    // Retry unconfirmed strict candidates once, after cards that have not been
                    // checked yet.
                    val checkedKeys = checked.mapTo(hashSetOf(), ::searchKey)
                    checked =
                        distinctListings(checked.filter { listingKeys(it).none(seen::contains) })
                    val retry =
                        if (requiresSearchReview)
                            freshBatch.filter {
                                val key = searchKey(it)
                                key !in checkedKeys &&
                                    (extraDeadline != null || key !in candidates.retried) &&
                                    savedReview(it.url)?.allowed != false
                            }
                        else emptyList()
                    val unchecked = available.drop(count)
                    val rest = unchecked + retry
                    pending =
                        rest
                            .takeIf { it.isNotEmpty() }
                            ?.let {
                                candidates.copy(
                                    cards = it,
                                    retried =
                                        if (extraDeadline == null)
                                            candidates.retried + retry.map(::searchKey)
                                        else candidates.retried,
                                )
                            }
                    cards += checked
                    if (sparseBDSM && cards.size in 1..2) startSimilar(cards)
                    else if (similarTasks.isNotEmpty()) similarTasks.values.forEach { it.cancel() }
                    for (card in checked) {
                        val key = searchKey(card)
                        if (key in candidates.categoryKeys) categories += key
                        seen.addAll(listingKeys(card))
                    }
                    // Retain the upstream cursor and unreviewed cards for the next page.
                    if (providerId == "TubeBDSM" && firstPage && cards.isNotEmpty()) break
                    if (preferRussianSearch && cards.size >= NOODLE_SEARCH_PAGE_SIZE) break
                    val sparse = firstPage && cards.size < minimum
                    val canFillSparsePage =
                        sparse &&
                            (pending != null || canFetch) &&
                            sparseDeadline?.let { remainingMillis(it) > 0 } != false
                    if (canFillSparsePage) useFastBudget = false
                    val ready =
                        !completeBatch ||
                            cards.size >= minimum ||
                            !canFillSparsePage && remainingMillis(reviewDeadline) <= 0 ||
                            unchecked.isEmpty() &&
                                retry.isNotEmpty() &&
                                !(canFillSparsePage && canFetch)
                    if (extraDeadline != null) {
                        if (
                            remainingMillis(extraDeadline) <= 0 ||
                                unchecked.isEmpty() && retry.isNotEmpty()
                        )
                            break
                    } else if (ready) {
                        if (
                            page != 1 ||
                                cards.isEmpty() ||
                                sparseBDSM && cards.size in 1..2 ||
                                pending == null && !canFetch
                        )
                            break
                        extraDeadline =
                            minOf(
                                listingDeadline - LISTING_RESERVE_NS,
                                System.nanoTime() + FIRST_PAGE_EXTRA_MS * NS_PER_MS,
                            )
                        if (remainingMillis(extraDeadline) <= 0) break
                        useFastBudget = false
                        if (!completeBatch) {
                            val full = finishFirstSearch(history, extraDeadline) ?: break
                            pending =
                                SearchCandidates(
                                    distinctListings(full.items),
                                    history.reviewRank,
                                    history.categoryKeys,
                                )
                            canFetch = full.hasNext
                            nextSourcePage = 2
                            completeBatch = true
                        }
                    }
                }

                early.values.forEach { it.cancel() }
                if (categories.isNotEmpty()) cards.sortBy { searchKey(it) in categories }
                val matches = cards.filter { isListable(it.url) }
                val related =
                    if (sparseBDSM && matches.size in 1..2) {
                        startSimilar(matches)
                        val available =
                            matches.flatMap { card ->
                                val task = similarTasks.getValue(searchKey(card))
                                if (task.isCancelled) emptyList()
                                else if (task.isCompleted) task.await()
                                else
                                    withTimeoutOrNull(
                                            remainingMillis(relatedDeadline - RELATED_MARGIN_NS)
                                        ) {
                                            task.await()
                                        }
                                        .orEmpty()
                            }
                        sparseSearchRecommendations(matches, available)
                    } else emptyList()
                similarTasks.values.forEach { it.cancel() }
                if (!preferRussianSearch) prefetchCards(matches)
                val coverBudget = if (source is NoodlePosterSource) NOODLE_COVER_MS else null
                val coverDeadline =
                    if (coverBudget != null) listingDeadline
                    else if (useFastBudget)
                        minOf(
                            listingDeadline,
                            maxOf(System.nanoTime() + FIRST_PAGE_MARGIN_NS, firstPageTarget),
                        )
                    else listingDeadline
                val withCachedPosters = distinctListings(cards).map(::cachedSearchPoster)
                val prepared =
                    when {
                        preferRussianSearch -> prepareNoodleSearchPosters(withCachedPosters)
                        page == 1 ->
                            SearchPosters.prepare(
                                withCachedPosters,
                                coverDeadline,
                                ::repairSearchPoster,
                                ::queueHomePoster,
                                coverBudget,
                            )
                        else -> withCachedPosters.also { ImagePrefetch.warm(it, priority = true) }
                    }
                firstPhotos?.cancel()
                if (preferRussianSearch) prefetchCards(prepared)
                ImagePrefetch.warm(related)
                val response =
                    newSearchResponseList(
                        distinctListings((prepared + related).filter { isListable(it.url) }),
                        pending != null || canFetch,
                    )
                if (providerId in recommendFromSearch && prepared.size > 1) {
                    synchronized(searchRecommendations) {
                        for (card in prepared) searchRecommendations[
                            CardKey(card.url, cacheKey.filtered)] = prepared
                    }
                }
                if (page == 1) {
                    val first = response.items.take(SEARCH_POSTER_COUNT)
                    history.reuseFirstUntil =
                        when {
                            first.isEmpty() || cacheKey.filtered != contentFilterEnabled -> 0L
                            history.pendingFirst != null -> System.nanoTime() + SEARCH_CACHE_NANOS
                            response.hasNext && response.items.size < SEARCH_PAGE_MINIMUM -> 0L
                            first.all(SearchPosters::confirmed) ->
                                System.nanoTime() + VERIFIED_SEARCH_CACHE_NANOS
                            else -> System.nanoTime() + SEARCH_CACHE_NANOS
                        }
                }
                if (previous?.pending != null)
                    history.pages[page - 1] = previous.copy(pending = null)
                history.pages[page] = SavedSearchPage(response, nextSourcePage, canFetch, pending)
                for (card in response.items) for (key in listingKeys(card)) {
                    if (page < (history.firstSeenAt[key] ?: Int.MAX_VALUE))
                        history.firstSeenAt[key] = page
                }
                history.latestPage = maxOf(history.latestPage, page)
                response
            }
        }

    private val cardBatch = Semaphore(1)

    private data class CardKey(val url: String, val filtered: Boolean)

    private data class OpenedCard(val time: Long, val detail: MovieLoadResponse)

    private val opened =
        java.util.Collections.synchronizedMap(BoundedMap<CardKey, OpenedCard>(OPEN_CARD_LIMIT))
    private val searchRecommendations =
        java.util.Collections.synchronizedMap(
            BoundedMap<CardKey, List<SearchResponse>>(RECOMMENDATION_CACHE_SIZE)
        )
    private val preparing = ConcurrentHashMap<CardKey, CompletableDeferred<Unit>>()

    private fun snapshot(card: MovieLoadResponse) =
        card.copy(trailers = card.trailers.toMutableList(), syncData = card.syncData.toMutableMap())

    private fun stripStablePoster(url: String?): Boolean =
        providerId == "Strip2" && url?.toHttpUrlOrNull()?.isHttps == true

    private fun cachedCard(key: CardKey): MovieLoadResponse? {
        val (time, card) = opened[key] ?: return null
        if (
            System.nanoTime() - time > DETAIL_MAX_AGE_NANOS ||
                !isListable(key.url) ||
                !accepts(card.name, card.tags.orEmpty() + Metadata.cardTags(key.url), card.plot)
        )
            return null
        return snapshot(card).also { fresh ->
            val existing = fresh.posterUrl
            val localCover =
                if (
                    source is NoodlePosterSource &&
                        (existing.isNullOrBlank() ||
                            !PosterRequests.confirmed(existing, fresh.posterHeaders.orEmpty()))
                )
                    source.cachedCover(key.url)
                else null
            (localCover ?: Metadata.savedPoster(key.url))
                ?.takeIf { it != fresh.posterUrl && !stripStablePoster(fresh.posterUrl) }
                ?.let { poster ->
                    val headers =
                        resolvedPosterHeaders(poster, key.url, fresh.posterHeaders.orEmpty())
                    val ready =
                        if (poster.startsWith("file:"))
                            runCatching { File(URI(poster)).isFile }.getOrDefault(false)
                        else PosterRequests.confirmed(poster, headers)
                    if (ready) {
                        fresh.posterUrl = poster
                        fresh.posterHeaders = headers
                    }
                }
            fresh.recommendations =
                recommendationCards(key, card.recommendations.orEmpty()).map(::cachedSearchPoster)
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
                val workers = Semaphore(2)
                coroutineScope {
                    cards
                        .take(DETAIL_SAMPLE)
                        .map { card ->
                            async(start = CoroutineStart.UNDISPATCHED) {
                                workers.withPermit {
                                    val key = CardKey(card.url, contentFilterEnabled)
                                    if (cachedCard(key) != null || !isListable(card.url))
                                        return@withPermit
                                    val ready = CompletableDeferred<Unit>()
                                    preparing[key] = ready
                                    try {
                                        RequestLimits.optional(DETAIL_MS) {
                                            loadCard(key, background = true)
                                        }
                                    } finally {
                                        ready.complete(Unit)
                                        preparing.remove(key, ready)
                                    }
                                }
                            }
                        }
                        .awaitAll()
                }
            } finally {
                cardPrefetchSlots.release()
                cardBatch.release()
            }
        }
    }

    override suspend fun load(url: String): LoadResponse =
        RequestLimits.required("Карточка") {
            if (source is OfflineCatalogue && source.isOfflineCategory(url)) {
                return@required source.load(url)
                    ?: throw ErrorLoadingException("Категория отсутствует в каталоге")
            }
            try {
                val key = CardKey(url, contentFilterEnabled)
                cachedCard(key)?.let {
                    return@required it
                }
                val prefetch = preparing[key]
                if (prefetch == null) cachedCard(key) ?: loadCard(key, background = false)
                else openWhilePreparing(key, prefetch)
            } catch (e: ErrorLoadingException) {
                if (excludedDetails.containsMatchIn(e.message.orEmpty())) {
                    reviews[CardKey(videoKey(url), contentFilterEnabled)] =
                        System.nanoTime() to Review(false, null)
                }
                if (providerId == "TubeSafari" && e.message == "Видео удалено или недоступно") {
                    removedVideos[videoKey(url)] = System.nanoTime()
                }
                throw e
            }
        }

    private suspend fun openWhilePreparing(key: CardKey, prefetch: Deferred<Unit>): LoadResponse =
        coroutineScope {
            val foreground = async {
                delay(DETAIL_PREFETCH_HEDGE_MS)
                cachedCard(key) ?: loadCard(key, background = false)
            }
            select<LoadResponse?> {
                    prefetch.onAwait { cachedCard(key) }
                    foreground.onAwait { it }
                }
                ?.also { foreground.cancel() } ?: foreground.await()
        }

    private fun recommendationCards(
        key: CardKey,
        proposed: List<SearchResponse>,
        limit: Int = RECOMMENDATION_LIMIT,
        verifiedOnly: Boolean = key.filtered,
    ): List<SearchResponse> {
        val current =
            if (source is NoodlePosterSource) NoodleCatalogue.keys(key.url)
            else Metadata.catalogueKeys(providerId, key.url)
        val eligible =
            (proposed + searchRecommendations[key].orEmpty()).filter { card ->
                listingKeys(card).none(current::contains) &&
                    isListable(card.url) &&
                    accepts(card.name, Metadata.cardTags(card.url)) &&
                    (!verifiedOnly || savedReview(card.url)?.allowed == true)
            }
        return distinctListings(eligible).take(limit)
    }

    private suspend fun loadCard(key: CardKey, background: Boolean): LoadResponse = coroutineScope {
        val url = key.url
        val saved = savedReview(url, DETAIL_MAX_AGE_NANOS)?.detail as? MovieLoadResponse
        val result =
            saved?.copy(
                trailers = saved.trailers.toMutableList(),
                syncData = saved.syncData.toMutableMap(),
            )
                ?: withContext(
                    if (background) Network.CacheDetail
                    else Network.OpeningDetail + Network.CacheDetail
                ) {
                    source.load(url)
                }
                ?: throw ErrorLoadingException("Источник не вернул карточку")
        val listedTags = Metadata.cardTags(url)
        val tagsSource =
            (source as? DetailTagSource) ?: (source as? AdaptedProvider)?.detailTagSource
        val missingTags =
            if (tagsSource != null && result.tags.isNullOrEmpty()) {
                async { RequestLimits.optional(TAGS_MS) { tagsSource.missingTags(url) }.orEmpty() }
            } else null
        if (
            missingTags == null &&
                !accepts(result.name, result.tags.orEmpty() + listedTags, result.plot)
        ) {
            throw ErrorLoadingException("Видео скрыто фильтром категорий")
        }
        result.plot = Metadata.description(result.plot, result.name)
        if (!stripStablePoster(result.posterUrl))
            result.posterUrl = Metadata.choosePoster(url, result.posterUrl)
        val initialRecommendations = result.recommendations.orEmpty()
        val recommendations = async {
            val candidates =
                recommendationCards(
                    key,
                    cards(initialRecommendations, expandTitles = false, warmPosters = false),
                    limit = RECOMMENDATION_LIMIT * 3,
                    verifiedOnly = false,
                )
            val checked =
                if (!key.filtered) candidates
                else {
                    val budget =
                        when (providerId) {
                            "Strip2" -> STRIP_DETAIL_MS
                            "Ebalka" -> EBALKA_DETAIL_MS
                            "NoodleMagazine" -> NOODLE_DETAIL_MS
                            else -> RECOMMENDATION_REVIEW_MS
                        }
                    val deadline = System.nanoTime() + budget * NS_PER_MS
                    withContext(Network.CacheDetail) {
                        Network.catalogue {
                            reviewedCards(candidates, deadline, returnAfter = RECOMMENDATION_LIMIT)
                        }
                    }
                }
            val available = recommendationCards(key, checked).map(::cachedSearchPoster)
            if (providerId == "Strip2") {
                SearchPosters.prepare(
                    available,
                    System.nanoTime() + DETAIL_MARGIN_NS,
                    ::repairSearchPoster,
                    ::queuePoster,
                    preserveOrder = true,
                )
            } else {
                if (source is PosterSource)
                    available
                        .filterIsInstance<MovieSearchResponse>()
                        .filter { it.posterUrl.isNullOrBlank() }
                        .take(POSTER_SAMPLE)
                        .forEach(::queuePoster)
                available
            }
        }
        if (result is MovieLoadResponse) {
            val provider = source as? PosterSource
            val noodle = provider as? NoodlePosterSource
            val fromHome = noodle?.isRecentHomeCard(url) == true
            val existing =
                if (fromHome) noodle?.listingPoster(result.posterUrl) ?: result.posterUrl
                else result.posterUrl
            val headers = Network.imageHeaders(existing, url) + result.posterHeaders.orEmpty()
            val local =
                noodle?.cachedCover(url) ?: if (fromHome) noodle?.cachedHomeThumbnail(url) else null
            val ready =
                existing != null &&
                    (PosterRequests.confirmed(existing, headers) ||
                        existing.startsWith("file:") &&
                            runCatching { File(URI(existing)).isFile }.getOrDefault(false))
            val needsReplacement =
                existing.isNullOrBlank() || PosterRequests.knownUnavailable(existing, headers)
            val keepNoodlePoster = providerId == "NoodleMagazine" && !needsReplacement
            val poster =
                local
                    ?: if (
                        provider == null ||
                            keepNoodlePoster ||
                            ready && provider !is NoodlePosterSource
                    )
                        existing
                    else {
                        if (!needsReplacement && missingTags == null)
                            ImagePrefetch.warm(existing, headers)
                        val budget =
                            when {
                                providerId == "Strip2" -> STRIP_POSTER_MS
                                fromHome -> HOME_POSTER_MS
                                noodle != null && !background -> NOODLE_POSTER_MS
                                needsReplacement -> REPLACEMENT_MS
                                else -> EXISTING_POSTER_REPAIR_MS
                            }
                        resolvePoster(provider, url, existing, headers, timeoutMs = budget)
                            ?.takeUnless { PosterRequests.knownUnavailable(it, headers) }
                            ?: existing.also {
                                queuePoster(
                                    newMovieSearchResponse(result.name, url, TvType.NSFW) {
                                        posterUrl = existing
                                        posterHeaders = headers
                                    }
                                )
                            }
                    }
            result.posterHeaders =
                if (poster != null && poster != result.posterUrl) {
                    Metadata.rememberPoster(url, poster)
                    result.posterUrl = poster
                    resolvedPosterHeaders(poster, url, headers)
                } else headers
            if (missingTags == null)
                ImagePrefetch.warm(result.posterUrl, result.posterHeaders.orEmpty())
        }
        val tags = missingTags?.await() ?: result.tags.orEmpty()
        if (missingTags != null) {
            if (!accepts(result.name, tags + listedTags, result.plot))
                throw ErrorLoadingException("Видео скрыто фильтром категорий")
            if (result is MovieLoadResponse)
                ImagePrefetch.warm(result.posterUrl, result.posterHeaders.orEmpty())
        }
        result.tags = tags.mapNotNull(Metadata::tag).distinctBy { it.lowercase() }
        result.recommendations = recommendations.await()
        if (result is MovieLoadResponse && key.filtered == contentFilterEnabled) {
            opened[key] = OpenedCard(System.nanoTime(), snapshot(result))
        }
        ImagePrefetch.warm(result.recommendations.orEmpty())
        result
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean =
        RequestLimits.required("Плеер", PLAYER_TIMEOUT_MS) {
            val emitted = java.util.concurrent.atomic.AtomicBoolean()
            val rejected = java.util.concurrent.atomic.AtomicReference<Int>()
            val resolutions =
                if (providerId in uniqueResolutions) ConcurrentHashMap.newKeySet<Int>() else null
            try {
                coroutineScope {
                    source.loadLinks(data, isCasting, subtitleCallback) { link ->
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            val interceptor =
                                if (link.isM3u8) source.getVideoInterceptor(link) else null
                            val result = QualityLinks.select(link, interceptor)
                            result.rejectedStatus?.let { rejected.compareAndSet(null, it) }
                            for (choice in result.links) {
                                // The same resolution can be available as both MP4 and HLS.
                                if (
                                    resolutions != null &&
                                        choice.name.isEmpty() &&
                                        choice.quality > 0 &&
                                        choice.quality != Qualities.Unknown.value &&
                                        !resolutions.add(choice.quality)
                                )
                                    continue
                                callback(choice)
                                emitted.set(true)
                            }
                        }
                    }
                }
                if (!emitted.get()) rejected.get()?.let { throw Playback.mediaError(it) }
            } catch (e: ErrorLoadingException) {
                if (
                    !emitted.get() && providerId in tracksRemovedVideos && Playback.missingMedia(e)
                ) {
                    removedVideos[videoKey(data)] = System.nanoTime()
                }
                throw e
            }
            if (emitted.get()) removedVideos.remove(videoKey(data))
            emitted.get()
        }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? =
        source.getVideoInterceptor(extractorLink)
}
