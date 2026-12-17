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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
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

private const val TUBE_ROW_SLOTS = 4
private const val DEFAULT_ROW_SLOTS = 3
private const val POSTER_PADDING_MS = 500L
private const val TITLE_SLOTS = 4
private const val REMOVED_CACHE_SIZE = 128
private const val REMOVED_TTL_NS = 300_000_000_000L
private const val TITLE_TIMEOUT_MS = 2500L
private const val TITLE_BUDGET_NS = 3_000_000_000L
private const val REVIEW_CACHE_SIZE = 128
private const val MAX_REVIEW_SLOTS = 12
private const val HIGH_REVIEW_SLOTS = 8
private const val STANDARD_REVIEW_SLOTS = 6
private const val DEFAULT_REVIEW_SLOTS = 4
private const val HOME_REVIEW_SLOTS = 12
private const val CARD_REVIEW_MS = 3500L
private const val DRAIN_MS = 300L
private const val DEFAULT_BATCH = 6
private const val HOME_CANDIDATES = 18
private const val HOME_BATCH = 4
private const val HOME_MINIMUM = 4
private const val HOME_CHECK_NS = 6_000_000_000L
private const val HOME_SAMPLE = 12
private const val HOME_RESERVE_NS = 6_000_000_000L
private const val LARGE_ROW_SIZE = 24
private const val ROW_SIZE = 20
internal const val PRIORITY_CARDS = 3
private const val SEARCH_HISTORY_SIZE = 32
private const val ALIAS_MS = 3000L
private const val QUERY_MS = 2200L
private const val SHORT_MERGE_MS = 800L
private const val RELATED_MS = 3_500L
private const val RELATED_DETAIL_MS = 2_000L
private const val INITIAL_REVIEW_NS = 3_500_000_000L
private const val RECHECK_LIMIT = 6
private const val RECHECK_MS = 1_250L
private const val RELATED_MARGIN_NS = 500_000_000L
private const val CACHED_NOODLE_COVER_MS = 6_200L
private const val NOODLE_COVER_MS = 3_400L
private const val OPEN_CARD_LIMIT = 12
private const val RECOMMENDATION_CACHE_SIZE = 72
private const val EBALKA_LISTING_KEYS = 512
private const val DETAIL_SAMPLE = 3
private const val DETAIL_MS = 3500L
private const val TAGS_MS = 5700L
private const val STRIP_DETAIL_MS = 6_000L
private const val EBALKA_OPENING_MS = 2_000L
private const val EBALKA_DETAIL_MS = 7_500L
private const val NOODLE_DETAIL_MS = 5_500L
private const val PLAYER_TIMEOUT_MS = 45_000L

private const val DETAIL_MAX_AGE_NANOS = 75_000_000_000L
private const val DETAIL_PREFETCH_HEDGE_MS = 40L
private const val SEARCH_REVIEW_LIMIT = 7
private const val SEARCH_LOCK_RESERVE_MS = 4_000L
private val higherReviewConcurrency =
    setOf(
        "HurtSex",
        "PornVideos",
        "RoughXXXTube",
        "ThisVid",
        "TubeBDSM",
        "TubeSafari",
        "Vpoisk",
        "XHamster",
        "Xnxx",
    )
private const val NOODLE_SEARCH_POSTER_BUDGET_MS = 10_000L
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
private const val FIRST_PAGE_MERGE_MS = 1_700L
private const val TAXONOMY_PAGE_TIMEOUT_MS = 4_500L
internal val russianLetters = Regex("[А-Яа-яЁё]")
private val englishLetters = Regex("[A-Za-z]")
private val uniqueResolutions = setOf("Beeg", "EPorner", "TubeBDSM")
private val tracksRemovedVideos = setOf("HcBDSMX", "HurtSex", "PornVideos", "TubeSafari")
internal val recommendFromSearch =
    setOf("Ebalka", "HurtSex", "NoodleMagazine", "PornVideos", "PornoRussia", "TubeBDSM")
private const val HOME_REVIEW_BUDGET_MS = 3_500L
private const val HOME_REVIEW_BATCH_SIZE = 3
const val RECOMMENDATION_LIMIT = 12
private const val RECOMMENDATION_REVIEW_MS = 3_500L
private val cardPrefetchSlots = Semaphore(2)
private val activeFirstSearches = AtomicInteger()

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

    private val searchPolicy = source as? SearchPolicy

    private val titleLanguage
        get() = searchPolicy?.preferredTitleLanguage.orEmpty()

    private val preferRussianSearch
        get() = providerId == "NoodleMagazine"

    override val searchTimeoutMs: Long?
        get() = source.searchTimeoutMs

    private val searchBudgetMs
        get() = searchPolicy?.listingTimeoutMs ?: LISTING_TIMEOUT_MS

    private val firstPageMergeMs =
        when (providerId) {
            "RoughXXXTube",
            "TubeBDSM",
            "TubeSafari" -> SHORT_MERGE_MS
            else -> FIRST_PAGE_MERGE_MS
        }

    private val searchPosterReserveMs
        get() = if (preferRussianSearch) NOODLE_SEARCH_POSTER_BUDGET_MS + POSTER_PADDING_MS else 0L

    private val titlePermits = Semaphore(TITLE_SLOTS)
    private val requiresListingReview
        get() =
            searchPolicy?.requiresListingReview == true ||
                (source as? AdaptedProvider)?.requiresListingReview == true

    private val requiresSearchReview
        get() =
            searchPolicy?.requiresSearchReview == true ||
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
        val allowed = distinctListings(items.filter(::visibleCard))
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

    private val detailPrefetch =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + Network.Background)
    private val covers = ProviderPosters(source, providerId, detailPrefetch)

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
    private val slowMetadata = providerId == "Strip2" || providerId == "TubeSafari"
    private val reviewPermits =
        Semaphore(
            when {
                providerId in setOf("Strip2", "TubeBDSM", "NoodleMagazine", "Ebalka") ->
                    MAX_REVIEW_SLOTS
                providerId in higherReviewConcurrency -> HIGH_REVIEW_SLOTS
                requiresSearchReview || requiresListingReview -> STANDARD_REVIEW_SLOTS
                else -> DEFAULT_REVIEW_SLOTS
            }
        )

    private fun savedReview(url: String, maxAgeNanos: Long = 300_000_000_000L): Review? =
        reviews[CardKey(videoKey(url), contentFilterEnabled)]
            ?.takeIf { System.nanoTime() - it.first < maxAgeNanos }
            ?.second

    private val homeReviewPermits = Semaphore(HOME_REVIEW_SLOTS)

    private class ReviewGate(val mutex: Mutex = Mutex(), var users: Int = 1)

    private val reviewGates = ConcurrentHashMap<Pair<CardKey, Boolean>, ReviewGate>()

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
        // Homepage metadata can be less strict, so it uses a separate gate.
        val gateKey = key to home
        val gate = reviewGates.compute(gateKey) { _, pending ->
            pending?.also { it.users++ } ?: ReviewGate()
        }!!
        return try {
            RequestLimits.optional(remainingMillis(deadline)) {
                gate.mutex.withLock {
                    cached() ?: fetchReview(card, key, deadline, home)
                }
            }
        } finally {
            reviewGates.computeIfPresent(gateKey) { _, pending ->
                pending.takeIf { --it.users > 0 }
            }
        }
    }

    private suspend fun fetchReview(
        card: SearchResponse,
        key: CardKey,
        deadline: Long,
        home: Boolean,
    ): Review? {
        val result =
            RequestLimits.optional(remainingMillis(deadline)) {
                val permits =
                    if (home && (quickHomepage || this@ReliableProvider.home.catalogueReview))
                        homeReviewPermits
                    else reviewPermits
                permits.withPermit {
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
        val normalized = items.filter(::visibleCard).map { normalizeCard(it) }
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
                        if (!firstPage || providerId == null) Int.MAX_VALUE
                        else searchPolicy?.firstPageReviewTarget ?: DEFAULT_BATCH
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

    private val home = ProviderHome(source, providerId, randomHome, covers, ::visibleCard)

    private suspend fun reviewOpeningCards(items: List<SearchResponse>): List<SearchResponse> {
        val first = items.take(HOME_BATCH)
        val deadline = System.nanoTime() + EBALKA_OPENING_MS * NS_PER_MS
        val verified =
            withContext(Network.CacheDetail) {
                Network.catalogue { reviewedCards(first, deadline, home = true) }
            }
        val approved = verified.mapTo(hashSetOf(), ::searchKey)
        // Timeouts are inconclusive. Keep unverified entries behind confirmed cards,
        // while a rejected detail stays hidden even when it was the first result.
        return verified + items.filter { searchKey(it) !in approved && visibleCard(it) }
    }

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

    private suspend fun prepareHomeRow(
        items: List<SearchResponse>,
        deadline: Long,
        fastReview: Boolean,
    ): List<SearchResponse> {
        val visible =
            cards(
                items,
                expandTitles = !requiresListingReview,
                warmPosters = !fastReview && !home.catalogueReview,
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
                                returnAfter = DEFAULT_BATCH,
                                home = true,
                            )
                        }
                    "PornVideos",
                    "RoughXXXTube",
                    "Strip2" ->
                        reviewedCards(
                            visible.take(ROW_SIZE),
                            reviewDeadline,
                            returnAfter = DEFAULT_BATCH,
                        )
                    "Poebon",
                    "SexStudentki" ->
                        withContext(Network.CacheDetail) {
                            Network.catalogue {
                                reviewedCards(visible, reviewDeadline, home = true)
                            }
                        }
                    else -> reviewedCards(visible, reviewDeadline)
                }
            } else visible
        rememberListing(checked)
        ImagePrefetch.warm(checked, priority = true)

        return covers.withResolvedPosters(checked, home = true, missingOnly = fastReview)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        RequestLimits.required("Главная", LISTING_TIMEOUT_MS) {
            if (source is OfflineCatalogue) {
                return@required source.getMainPage(page, request)
                    ?: newHomePageResponse(emptyList(), false)
            }
            if (quickHomepage)
                return@required home.browse(page, request) { items ->
                    val visible = cards(items, expandTitles = false, warmPosters = false)
                    val checked =
                        when {
                            requiresListingReview -> reviewHomeRow(visible)
                            providerId == "Ebalka" && contentFilterEnabled && page == 1 ->
                                reviewOpeningCards(visible)
                            else -> visible
                        }
                    rememberListing(checked)
                    checked
                }
            val deadline = System.nanoTime() + LISTING_TIMEOUT_MS * NS_PER_MS
            val result =
                home.standard(page, request)
                    ?: return@required newHomePageResponse(emptyList(), false)
            val rows = coroutineScope {
                result.items
                    .map { row ->
                        async {
                            if (home.fastHome) {
                                val catalogue =
                                    row.list.filter(::visibleCard).map { normalizeCard(it) }
                                val ready = covers.fastHomeCards(catalogue)
                                rememberListing(ready)
                                ImagePrefetch.warm(ready, priority = true)
                                return@async row.copy(list = ready)
                            }
                            row.copy(list = prepareHomeRow(row.list, deadline, home.fastReview))
                        }
                    }
                    .awaitAll()
            }
            val listed = rows.flatMap { it.list }
            ImagePrefetch.warm(listed.drop(PRIORITY_CARDS))
            val visibleRows = rows.filter { it.list.isNotEmpty() }
            prefetchCards(listed)
            newHomePageResponse(visibleRows, result.hasNext)
        }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query, 1).items

    private val searchCompletion = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class SearchCacheKey(val query: String, val filtered: Boolean)

    private val searchHistory = BoundedMap<SearchCacheKey, SearchHistory>(SEARCH_HISTORY_SIZE)

    private fun visibleCard(card: SearchResponse) =
        isListable(card.url) && accepts(card.name, Metadata.cardTags(card.url))

    private fun searchKey(card: SearchResponse): String =
        if (source is NoodlePosterSource && searchPolicy?.translateQueries == true)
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
        val requests =
            SearchQueries(query, page, history, providerId, requiresSearchReview) { term ->
                val response = aggregateCatalogue { source.search(term, page) }
                if (response != null) {
                    onListing(response, term == query)
                    val first =
                        response.items
                            .asSequence()
                            .filter(::visibleCard)
                            .take(SEARCH_POSTER_COUNT)
                            .map { normalizeCard(it, title = it.name) }
                            .toList()
                    ImagePrefetch.warm(first, priority = true)
                }

                response
            }
        val responses = requests.responses(forms, companion)
        history.reviewRank =
            if (requiresSearchReview && responses.count { it.items.isNotEmpty() } > 1) {
                buildMap {
                    for (response in responses) response.items.forEachIndexed { index, card ->
                        val key = searchKey(card)
                        put(key, minOf(get(key) ?: Int.MAX_VALUE, index))
                    }
                }
            } else emptyMap()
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

    private data class QueryTerms(
        val aliases: Set<String>,
        val forms: List<String>,
        val translates: Boolean,
    )

    private fun queryTerms(query: String): QueryTerms {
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
        val russianOnly = searchPolicy?.russianTitlesOnly == true
        val translates =
            bilingual &&
                searchPolicy?.translateQueries != false &&
                (source as? AdaptedProvider)?.translateQueries != false &&
                (providerId != "XHamster" || originalIsRussian) &&
                !(russianOnly && Translation.target(query) == "en") &&
                !(preferRussianSearch && originalIsRussian)
        // PornoRussia matches all forms in one pass over the same catalogue.
        if (providerId == "PornoRussia" && "порка" in aliases)
            return QueryTerms(aliases, emptyList(), false)
        val forms =
            Translation.catalogueAliases(aliases, providerId)
                .ifEmpty {
                    if (translates) Translation.searchForms(query, providerId) else emptySet()
                }
                .filterNot { russianOnly && Translation.target(it) == "ru" }

        return QueryTerms(aliases, forms, translates)
    }

    private suspend fun combinedSearch(
        query: String,
        page: Int,
        history: SearchHistory,
        onListing: (SearchResponseList, Boolean) -> Unit,
    ): SearchResponseList = coroutineScope {
        val (aliases, forms, translates) = queryTerms(query)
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
        // The translated category lookup depends on the translation and the original
        // category cursors, but does not need to wait for either text search to finish.
        val feeds = taxonomy.await().toMutableList()
        val translated = companion.await()
        val translatedTerms = translated?.let(TaxonomySearch::terms).orEmpty() - originalTerms
        if (page == 1 && translatedTerms.isNotEmpty()) {
            feeds += taxonomyResults(translatedTerms, page, history, aliases, discoverMore = true)
        }
        val search = matches.await()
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
        if (
            page == 1 &&
                providerId in setOf("Ebalka", "PornoRussia") &&
                search.getOrNull()?.items.isNullOrEmpty() &&
                feeds.none { it.items.isNotEmpty() }
        ) {
            val local = home.matchingTitles(listOfNotNull(query, translated) + forms)
            if (local.isNotEmpty()) return@coroutineScope newSearchResponseList(local, false)
        }
        mergeSearchResults(search, feeds, history)
    }

    private fun mergeSearchResults(
        search: Result<SearchResponseList>,
        feeds: List<SearchResponseList>,
        history: SearchHistory,
    ): SearchResponseList {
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
        return newSearchResponseList(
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
        val fullOriginal = CompletableDeferred<SearchResponseList>()
        val translated = CompletableDeferred<SearchResponseList>()
        val forwardListings = java.util.concurrent.atomic.AtomicBoolean(true)
        val combined =
            searchCompletion.async {
                val branch = SearchHistory()
                val response =
                    RequestLimits.required("Поиск", searchBudgetMs) {
                        combinedSearch(query, 1, branch) { listing, isOriginal ->
                            if (forwardListings.get()) onListing(listing, isOriginal)
                            if (isOriginal) {
                                original.complete(listing)
                                if (listing.items.size >= SEARCH_PAGE_SIZE)
                                    fullOriginal.complete(listing)
                            } else if (listing.items.isNotEmpty()) translated.complete(listing)
                        }
                    }
                CompletedFirstSearch(response, branch)
            }
        suspend fun firstReady(partial: Deferred<SearchResponseList>) =
            select<FirstSearchBatch> {
                combined.onAwait { FirstSearchBatch(mergeFirstSearch(history, it)) }
                partial.onAwait { FirstSearchBatch(it, complete = false) }
            }

        try {
            // Start checking a full native page while the other language is still loading.
            val batch =
                withTimeoutOrNull(firstPageMergeMs) { firstReady(fullOriginal) }
                    ?: firstReady(original)
            if (batch.complete) return batch
            val eligible =
                batch.response.items
                    .asSequence()
                    .filter(::visibleCard)
                    .distinctBy(::searchKey)
                    .take(SEARCH_PAGE_MINIMUM)
                    .count()
            val tube = providerId == "TubeBDSM"
            val minimum = if (tube) 1 else SEARCH_PAGE_MINIMUM
            val result =
                when {
                    eligible >= minimum -> batch
                    tube || (providerId == "HurtSex" && batch.response.items.isEmpty()) ->
                        firstReady(translated)
                    else -> FirstSearchBatch(mergeFirstSearch(history, combined.await()))
                }
            if (!result.complete) history.pendingFirst = combined
            return result
        } finally {
            forwardListings.set(false)
            if (history.pendingFirst !== combined) combined.cancel()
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

    private suspend fun awaitSimilar(
        matches: List<SearchResponse>,
        tasks: Map<String, Deferred<List<SearchResponse>>>,
        deadline: Long,
    ): List<SearchResponse> =
        matches.flatMap { card ->
            val task = tasks.getValue(searchKey(card))
            when {
                task.isCancelled -> emptyList()
                task.isCompleted -> task.await()
                else ->
                    withTimeoutOrNull(remainingMillis(deadline - RELATED_MARGIN_NS)) {
                            task.await()
                        }
                        .orEmpty()
            }
        }

    private fun sparseSearchRecommendations(
        matches: List<SearchResponse>,
        related: List<SearchResponse>,
    ): List<SearchResponse> {
        val matched = matches.flatMap(::listingKeys).toSet()
        return distinctListings(related).filter {
            visibleCard(it) && listingKeys(it).none(matched::contains)
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (page < 1 || !accepts(query, emptyList()))
            return newSearchResponseList(emptyList(), false)
        if (page == 1) activeFirstSearches.incrementAndGet()
        val result = try {
            searchListing(query, page)
        } finally {
            if (page == 1) activeFirstSearches.decrementAndGet()
        }
        prefetchCards(result.items)
        return result
    }

    private suspend fun searchListing(query: String, page: Int): SearchResponseList {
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
                searchBudgetMs + maxOf(SEARCH_LOCK_RESERVE_MS, searchPosterReserveMs),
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
    ): SearchResponseList {
        val first = page == 1
        val strictSpanking = providerId == "Ebalka" && "порка" in Translation.searchAliases(query)
        val sparse = if (first && !strictSpanking) searchPolicy?.sparseFirstPage else null
        val timeout = searchBudgetMs + searchPosterReserveMs + (sparse?.relatedReserveMs ?: 0L)
        return RequestLimits.required("Поиск", timeout) {
            val englishQuery =
                !russianLetters.containsMatchIn(query) && englishLetters.containsMatchIn(query)
            val quick =
                first &&
                    providerId in slowFirstPageSources &&
                    !(preferRussianSearch && englishQuery)
            val timing = SearchTiming(searchBudgetMs, first, sparse, quick)
            PageLoader(query, page, history, timing, CoroutineScope(coroutineContext), strictSpanking)
                .load(cacheKey.filtered)
        }
    }

    private inner class PageLoader(
        val query: String,
        val page: Int,
        val history: SearchHistory,
        val timing: SearchTiming,
        scope: CoroutineScope,
        private val strictSpanking: Boolean,
    ) {
        private val previous by lazy(LazyThreadSafetyMode.NONE) { history.pages[page - 1] }
        private val cursor by lazy(LazyThreadSafetyMode.NONE) { SearchCursor(page, previous) }
        private val cards = mutableListOf<SearchResponse>()
        private val categories = hashSetOf<String>()
        private val checks = SearchCardChecks(timing, scope)
        private var pendingPosters: Deferred<List<SearchResponse>>? = null
        private var warmed = emptyList<SearchResponse>()
        private var refreshed: SearchResponseList? = null
        private val tube = providerId == "TubeBDSM"

        suspend fun load(filtered: Boolean): SearchResponseList {
            if (
                timing.firstPage &&
                    history.pendingFirst?.isCompleted == true &&
                    history.latestPage < 2
            ) {
                refreshed =
                    finishFirstSearch(history, timing.listing)?.also {
                        history.pages.clearFirst()
                        history.firstSeenAt.clear()
                    }
            }
            history.pages[page]?.let {
                return cached(it)
            }
            val seen = history.seenBefore(page)
            var more = true
            while (more && cards.size < SEARCH_BUFFER_SIZE) {
                val deadline = timing.fetchDeadline(cards.size)
                val candidates = cursor.pending ?: fetch(deadline) ?: break
                val reviewUntil = timing.reviewDeadline(deadline, requiresSearchReview)
                more = collectBatch(candidates, seen, reviewUntil)
            }
            return finish(filtered)
        }

        private suspend fun finish(filtered: Boolean): SearchResponseList {
            checks.early.values.forEach { it.cancel() }
            if (categories.isNotEmpty()) cards.sortBy { searchKey(it) in categories }
            val matches = distinctListings(cards.filter { isListable(it.url) })
            rememberListing(matches, filtered)
            val related = checks.related(matches)
            val preview = pendingPosters
            val prepared =
                if (preview != null && matches.take(warmed.size) == warmed) {
                    preview.await() + matches.drop(warmed.size).map(covers::cachedSearchPoster)
                } else {
                    preview?.cancel()
                    posters(matches)
                }
            checks.firstPhotos?.cancel()
            ImagePrefetch.warm(related)
            val visible =
                if (related.isEmpty()) prepared.filter { isListable(it.url) }
                else distinctListings((prepared + related).filter { isListable(it.url) })
            val response = newSearchResponseList(visible, cursor.hasNext)
            val sameFilter = filtered == contentFilterEnabled
            history.save(page, cursor.saved(response), sameFilter, ::listingKeys)
            return response
        }

        private suspend fun cached(saved: SavedSearchPage): SearchResponseList {
            val items = saved.response.items
            val fresh = distinctListings(items.filter(::visibleCard))
            val visible = posters(fresh, items.size)
            rememberListing(visible)
            val response = newSearchResponseList(visible, saved.response.hasNext)
            if (preferRussianSearch) history.pages[page] = saved.copy(response = response)
            return response
        }

        private suspend fun posters(
            items: List<SearchResponse>,
            cachedSize: Int? = null,
        ): List<SearchResponse> {
            val fresh = items.map(covers::cachedSearchPoster)
            val cached = cachedSize != null
            val budget =
                when {
                    source !is NoodlePosterSource -> null
                    cached -> CACHED_NOODLE_COVER_MS
                    else -> NOODLE_COVER_MS
                }
            val deadline = if (cached || budget != null) timing.listing else timing.coverDeadline()
            return when {
                preferRussianSearch ->
                    SearchPosters.prepareAll(
                            fresh,
                            NOODLE_SEARCH_POSTER_BUDGET_MS,
                            covers::repairSearchPoster,
                        )
                        .also { ImagePrefetch.warm(it, priority = true) }
                !timing.firstPage || cachedSize == fresh.size && confirmedPosters(fresh) ->
                    fresh.also { ImagePrefetch.warm(it, priority = true) }
                else ->
                    SearchPosters.prepare(
                        fresh,
                        deadline,
                        covers::repairSearchPoster,
                        covers::queueHomePoster,
                        budget,
                    )
            }
        }

        private suspend fun collectBatch(
            candidates: SearchCandidates,
            seen: MutableSet<String>,
            reviewUntil: Long,
        ): Boolean {
            val available =
                candidates.cards.filter {
                    listingKeys(it).none(seen::contains) &&
                        visibleCard(it) &&
                        (!strictSpanking || Translation.matchesSpankingTitle(it.name))
                }
            val count = cursor.capacity(preferRussianSearch, timing.expanding) - cards.size
            val batch = available.take(count)
            if (providerId == "HcBDSMX") recheckDuplicates(batch, seen, reviewUntil)
            val fresh = checks.unseen(batch, seen)
            val checked = checks.verify(fresh, batch.size, candidates.reviewRank, reviewUntil)
            val tooFew = !tube && cards.size + checked.size < timing.minimum
            if (!cursor.complete && (checked.isEmpty() || tooFew)) {
                timing.fast = false
                if (checked.isEmpty()) timing.review = null
                cards += checked
                checked.flatMapTo(seen, ::listingKeys)
                return true
            }
            val unchecked = available.drop(count)
            cursor.pending = checks.remainder(candidates, unchecked, fresh, checked)
            val accepted = checks.unseen(checked, seen)
            cards += accepted
            checks.updateSimilar(cards)
            for (card in accepted) {
                val key = searchKey(card)
                if (key in candidates.categoryKeys) categories += key
                seen.addAll(listingKeys(card))
            }
            // If partner checks exhausted the page budget, give fresh results one chance.
            // Keep unverified retries behind them and keep the original overall search limit.
            if (
                providerId == "TubeSafari" && page > 1 && cards.isEmpty() &&
                    remainingMillis(reviewUntil) <= 0 && timing.review != timing.reviewLimit &&
                    remainingMillis(timing.reviewLimit) > 0 && cursor.hasNext
            ) {
                timing.review = timing.reviewLimit
                if (unchecked.isEmpty() && cursor.canRequest(false, 0)) {
                    val retry = cursor.pending
                    val next = fetch(timing.reviewLimit)
                    if (next != null) {
                        cursor.pending = next.copy(
                            cards = next.cards + retry?.cards.orEmpty(),
                            retried = retry?.retried.orEmpty(),
                        )
                    }
                }
                return cursor.pending != null
            }
            return shouldContinue(reviewUntil, unchecked.isEmpty() && cursor.pending != null)
        }

        private suspend fun recheckDuplicates(
            batch: List<SearchResponse>,
            seen: MutableSet<String>,
            deadline: Long,
        ) {
            val prior = previous?.response?.items.orEmpty()
            val possible = (batch + cards + prior).distinctBy { videoKey(it.url) }
            val counts =
                possible
                    .mapNotNull { Metadata.titleIdentity(it.name) }
                    .groupingBy { it }
                    .eachCount()
            val repeated =
                possible
                    .filter {
                        val occurrences = Metadata.titleIdentity(it.name)?.let(counts::get) ?: 0
                        !Metadata.hcHasDuration(it.url) && occurrences > 1
                    }
                    .take(RECHECK_LIMIT)
            if (repeated.isEmpty()) return
            withTimeoutOrNull(minOf(RECHECK_MS, remainingMillis(deadline))) {
                repeated.map { card -> async { review(card, deadline) } }.awaitAll()
            }
            prior.flatMapTo(seen, ::listingKeys)
            cards.flatMapTo(seen, ::listingKeys)
        }

        private suspend fun fetch(deadline: Long?): SearchCandidates? {
            if (!cursor.canRequest(timing.expanding, cards.size)) return null
            history.reviewRank = emptyMap()
            history.categoryKeys = emptySet()
            suspend fun request() =
                combinedSearch(query, cursor.nextSourcePage, history, checks::prepare)
            val first = if (cursor.nextSourcePage == 1) firstBatch() else null
            val result =
                when {
                    first != null -> first.response
                    deadline == null -> request()
                    else -> RequestLimits.optional(remainingMillis(deadline)) { request() }
                }
            return result?.let {
                cursor.advance(it, first?.complete != false, timing.expanding)
                history.candidates(distinctListings(it.items))
            }
        }

        private suspend fun firstBatch(): FirstSearchBatch? {
            val full = refreshed ?: finishFirstSearch(history, timing.reviewLimit)
            refreshed = null
            return when {
                full != null -> FirstSearchBatch(full)
                timing.review == null &&
                    timing.firstPage &&
                    cursor.complete &&
                    (timing.fast || (providerId != null && !preferRussianSearch)) ->
                    firstSearchBatch(query, history, checks::prepare)
                else -> null
            }
        }

        private suspend fun shouldContinue(deadline: Long, onlyRetries: Boolean): Boolean =
            when {
                tube && timing.firstPage && cards.isNotEmpty() -> false
                preferRussianSearch && cards.size >= NOODLE_SEARCH_PAGE_SIZE -> false
                timing.expanding -> remainingMillis(deadline) > 0 && !onlyRetries
                cursor.needsBatch(timing, cards.size, deadline, onlyRetries) -> true
                !cursor.hasNext || !timing.canExpand(cards.size) -> false
                else -> expand()
            }

        private suspend fun expand(): Boolean {
            val deadline = timing.expand(cards.size)
            if (!preferRussianSearch && categories.isEmpty() && cards.size >= timing.minimum) {
                val snapshot = cards.toList()
                if (slowMetadata || snapshot.size >= SearchPosters.CANDIDATES) {
                    warmed = snapshot
                    pendingPosters = checks.scope.async { posters(snapshot) }
                }
            }
            val hasTime = remainingMillis(deadline) > 0
            if (!hasTime || cursor.complete) return hasTime
            val full = finishFirstSearch(history, deadline)
            if (full != null)
                cursor.resumeFirst(history.candidates(distinctListings(full.items)), full.hasNext)
            return full != null
        }
    }

    private inner class SearchCardChecks(val timing: SearchTiming, val scope: CoroutineScope) {
        val early = ConcurrentHashMap<String, Deferred<Review?>>()
        var firstPhotos: Job? = null
        private val similar = mutableMapOf<String, Deferred<List<SearchResponse>>>()

        fun remainder(
            candidates: SearchCandidates,
            unchecked: List<SearchResponse>,
            fresh: List<SearchResponse>,
            checked: List<SearchResponse>,
        ): SearchCandidates? {
            val retry =
                if (requiresSearchReview) {
                    val accepted = checked.mapTo(hashSetOf(), ::searchKey)
                    fresh.filter {
                        val key = searchKey(it)
                        key !in accepted &&
                            (timing.expanding || key !in candidates.retried) &&
                            savedReview(it.url)?.allowed != false
                    }
                } else emptyList()
            if (unchecked.isEmpty() && retry.isEmpty()) return null
            val retried =
                if (timing.expanding) candidates.retried
                else candidates.retried + retry.map(::searchKey)
            return candidates.copy(cards = unchecked + retry, retried = retried)
        }

        fun unseen(items: List<SearchResponse>, seen: Set<String>) =
            distinctListings(items.filter { listingKeys(it).none(seen::contains) })

        fun prepare(response: SearchResponseList, original: Boolean) {
            if (!timing.firstPage || providerId == null) return
            if (timing.quickStart && !requiresSearchReview && !original) return
            val deadline = minOf(timing.reviewLimit, System.nanoTime() + INITIAL_REVIEW_NS)
            val visible =
                response.items
                    .asSequence()
                    .filter(::visibleCard)
                    .distinctBy(::searchKey)
                    .take(SEARCH_REVIEW_LIMIT)
                    .toList()
            synchronized(early) {
                if (!preferRussianSearch && visible.isNotEmpty() && firstPhotos == null) {
                    firstPhotos =
                        scope.launch {
                            SearchPosters.precheck(
                                visible.take(SEARCH_POSTER_COUNT).map { normalizeCard(it) }
                            )
                        }
                }
                for (card in visible) {
                    if (early.size >= SEARCH_REVIEW_LIMIT) break
                    early.computeIfAbsent(videoKey(card.url)) {
                        scope.async(Network.CacheDetail) { review(card, deadline) }
                    }
                }
            }
        }

        suspend fun verify(
            items: List<SearchResponse>,
            batchSize: Int,
            rank: Map<String, Int>,
            deadline: Long,
        ): List<SearchResponse> {
            val tube = providerId == "TubeBDSM"
            // A slow listing can leave only 250 ms for the first attempt. Keep the same
            // in-flight checks until reviewedCards reaches its target or the deadline.
            if (slowMetadata && timing.fast && timing.firstPage && !timing.expanding) {
                return prepareSearch(items, deadline, rank, early, firstPage = true)
            }
            val initial = timing.initialDeadline(deadline, tube && items.isNotEmpty(), batchSize)
            val checked =
                prepareSearch(items, initial, rank, early, timing.firstPage && !timing.expanding)
            val target = if (tube || !timing.firstPage) 1 else SEARCH_PAGE_MINIMUM
            if (initial >= deadline || checked.size >= target) return checked
            timing.fast = false
            return prepareSearch(items, deadline, rank, early, firstPage = true)
        }

        fun updateSimilar(cards: List<SearchResponse>) {
            if (timing.sparse == null) return
            if (cards.size in 1..2) {
                for (card in cards) similar.getOrPut(searchKey(card)) {
                    scope.async { findSearchRecommendations(card) }
                }
            } else similar.values.forEach { it.cancel() }
        }

        suspend fun related(matches: List<SearchResponse>): List<SearchResponse> {
            updateSimilar(matches)
            if (timing.sparse == null || matches.size !in 1..2) return emptyList()
            val available = awaitSimilar(matches, similar, timing.related)
            similar.values.forEach { it.cancel() }
            return sparseSearchRecommendations(matches, available)
        }
    }

    private val cardBatch = Semaphore(1)

    private data class CardKey(val url: String, val filtered: Boolean)

    private data class OpenedCard(val time: Long, val detail: MovieLoadResponse)

    private val opened =
        java.util.Collections.synchronizedMap(BoundedMap<CardKey, OpenedCard>(OPEN_CARD_LIMIT))
    private val listingRecommendations =
        java.util.Collections.synchronizedMap(
            BoundedMap<CardKey, List<SearchResponse>>(
                if (providerId == "Ebalka") EBALKA_LISTING_KEYS else RECOMMENDATION_CACHE_SIZE
            )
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
        val fresh =
            snapshot(card).also { fresh ->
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
                    recommendationCards(key, card.recommendations.orEmpty())
                        .map(covers::cachedSearchPoster)
            }
        // The review cache can evict peers before the open card expires. Rebuild
        // the recommendations through normal filtering instead of serving an empty cache hit.
        if (
            key.filtered &&
                fresh.recommendations.isNullOrEmpty() &&
                (!card.recommendations.isNullOrEmpty() ||
                    !listingRecommendations[key].isNullOrEmpty())
        )
            return null
        return fresh
    }

    // Keep peers from one query or category together. They still need a full review before display.
    private fun rememberListing(
        items: List<SearchResponse>,
        filtered: Boolean = contentFilterEnabled,
    ) {
        if (items.size < 2) return
        val peers = items.take(RECOMMENDATION_CACHE_SIZE)
        synchronized(listingRecommendations) {
            for (card in peers) listingRecommendations[CardKey(card.url, filtered)] = peers
        }
    }

    private fun prefetchCards(cards: List<SearchResponse>): Boolean {
        if (providerId == null || cards.isEmpty() || activeFirstSearches.get() > 0) return false
        if (!cardBatch.tryAcquire()) return false
        if (!cardPrefetchSlots.tryAcquire()) {
            cardBatch.release()
            return false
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
                                    if (
                                        activeFirstSearches.get() > 0 ||
                                            cachedCard(key) != null ||
                                            !isListable(card.url)
                                    ) return@withPermit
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
        return true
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
                try {
                    if (prefetch == null) cachedCard(key) ?: loadCard(key, background = false)
                    else openWhilePreparing(key, prefetch)
                } catch (error: Exception) {
                    if (source !is OfflineCatalogue || !Network.accessDenied(error)) throw error
                    source.savedVideo(url) ?: throw error
                }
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
            (proposed + listingRecommendations[key].orEmpty()).filter { card ->
                listingKeys(card).none(current::contains) &&
                    isListable(card.url) &&
                    accepts(card.name, Metadata.cardTags(card.url)) &&
                    (!verifiedOnly || savedReview(card.url)?.allowed == true)
            }
        return distinctListings(eligible).take(limit)
    }

    private suspend fun loadRecommendations(
        key: CardKey,
        initialRecommendations: List<SearchResponse>,
    ): List<SearchResponse> {
        val pool =
            recommendationCards(
                key,
                cards(initialRecommendations, expandTitles = false, warmPosters = false),
                limit = RECOMMENDATION_CACHE_SIZE,
                verifiedOnly = false,
            )
        // A completed search can already have enough fully reviewed peers. Do not
        // queue another page of detail requests while the user opens that result.
        val candidates = pool.take(RECOMMENDATION_LIMIT * 3)
        val ready = recommendationCards(key, pool)
        val checked =
            if (!key.filtered || ready.size == RECOMMENDATION_LIMIT) ready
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

        val selected = recommendationCards(key, checked)
        if (!key.filtered || selected.size >= RECOMMENDATION_LIMIT)
            return covers.featured(selected, home = false)

        // Give unreviewed peers a bounded chance when native related videos were
        // filtered out or slow. Never reuse a rejected result to fill the row.
        val pending =
            pool
                .filter { savedReview(it.url) == null }
                .sortedBy { it in candidates }
                .take(RECOMMENDATION_LIMIT)
        if (pending.isEmpty()) return covers.featured(selected, home = false)
        val extra =
            withContext(Network.CacheDetail) {
                Network.catalogue {
                    reviewedCards(
                        pending,
                        System.nanoTime() + CARD_REVIEW_MS * NS_PER_MS,
                        returnAfter = RECOMMENDATION_LIMIT - selected.size,
                    )
                }
            }
        return covers.featured(recommendationCards(key, selected + extra), home = false)
    }

    private suspend fun cardDetail(url: String, background: Boolean): LoadResponse {
        val saved = savedReview(url, DETAIL_MAX_AGE_NANOS)?.detail as? MovieLoadResponse
        return saved?.let(::snapshot)
            ?: withContext(
                if (background) Network.CacheDetail else Network.OpeningDetail + Network.CacheDetail
            ) {
                source.load(url)
            }
            ?: throw ErrorLoadingException("Источник не вернул карточку")
    }

    private suspend fun loadCard(key: CardKey, background: Boolean): LoadResponse = coroutineScope {
        val url = key.url
        val result = cardDetail(url, background)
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
        val recommendations = async { loadRecommendations(key, initialRecommendations) }
        if (result is MovieLoadResponse)
            covers.detail(result, url, background, warm = missingTags == null)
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
