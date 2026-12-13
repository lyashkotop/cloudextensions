package com.cloudextensions.russian

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.newHomePageResponse
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val HOME_LISTING_SLOTS = 5
private const val POEBON_OPENING_SIZE = 8
private const val EBALKA_LISTING_SLOTS = 8
private const val HOME_CACHE_SIZE = 16
private const val TUBE_QUEUE_MS = 9_000L
private const val FETCH_MS = 3_000L
private const val HOME_LISTING_BUDGET_MS = 5_000L
private const val HOME_QUEUED_LISTING_BUDGET_MS = 6_000L
private const val HOME_RESPONSE_CACHE_AGE_NANOS = 25_000_000_000L
private const val HOME_RECOVERY_AGE_NANOS = 120_000_000_000L

private const val HOME_LOOKAHEAD_MS = 600L

internal class ProviderHome(
    private val source: MainAPI,
    private val providerId: String?,
    private val randomHome: RandomHome,
    private val covers: ProviderPosters,
    private val visible: (SearchResponse) -> Boolean,
) {
    private val homeListingPriority = HomeCatalogue.needsListingPriority(providerId)
    private val homeListingSlots =
        Semaphore(if (providerId == "Ebalka") EBALKA_LISTING_SLOTS else HOME_LISTING_SLOTS)

    private data class HomeKey(
        val origin: String,
        val request: MainPageRequest,
        val filtered: Boolean,
    )

    private data class CachedHome(val storedAt: Long, val response: HomePageResponse)

    private val recentHome =
        java.util.Collections.synchronizedMap(BoundedMap<HomeKey, CachedHome>(HOME_CACHE_SIZE))

    // These sites search a partial catalogue when their native form fails. Include
    // exact title matches from other recently opened sections of this same site.
    fun matchingTitles(terms: List<String>): List<SearchResponse> {
        val filtered = ContentPolicy.enabledFor(providerId)
        val now = System.nanoTime()
        val rows =
            synchronized(recentHome) {
                recentHome.entries
                    .filter { (key, saved) ->
                        key.origin == source.mainUrl &&
                            key.filtered == filtered &&
                            now - saved.storedAt < HOME_RECOVERY_AGE_NANOS
                    }
                    .flatMap { it.value.response.items }
            }
        val items = rows.flatMap { it.list }.distinctBy { it.url }
        return terms
            .distinct()
            .flatMap { term ->
                items.filter { SearchListingEvidence.matchesTitle(it.name, term) && visible(it) }
            }
            .distinctBy { it.url }
    }

    private fun cachedRows(cached: CachedHome?, maxAge: Long): HomePageResponse? {
        if (cached == null || System.nanoTime() - cached.storedAt >= maxAge) return null
        val response = cached.response
        return when {
            response.items.any { row -> !row.list.all(visible) } -> null
            source is NoodlePosterSource ->
                newHomePageResponse(
                    response.items.map { it.copy(list = it.list.map(covers::cachedSearchPoster)) },
                    response.hasNext,
                )
            else -> response
        }
    }

    private suspend fun listing(page: Int, request: MainPageRequest): HomePageResponse? {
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
        suspend fun attempt(): HomePageResponse? {
            val budget =
                when {
                    providerId == "TubeBDSM" -> TUBE_QUEUE_MS
                    homeListingPriority -> HOME_QUEUED_LISTING_BUDGET_MS
                    else -> HOME_LISTING_BUDGET_MS
                }
            val result = RequestLimits.optional(budget) { fetch() }
            // Retry a failed opening request once, never a confirmed empty category or later page.
            if (result != null || page != 1) return result
            return RequestLimits.optional(FETCH_MS) { fetch() }
        }
        return if (homeListingPriority) homeListingSlots.withPermit { attempt() } else attempt()
    }

    suspend fun browse(
        page: Int,
        request: MainPageRequest,
        prepare: suspend (List<SearchResponse>) -> List<SearchResponse>,
    ): HomePageResponse {
        val key = HomeKey(source.mainUrl, request, ContentPolicy.enabledFor(providerId))
        val cached = if (page == 1) recentHome[key] else null
        val hit = cachedRows(cached, HOME_RESPONSE_CACHE_AGE_NANOS)
        if (hit != null) return hit
        val result = listing(page, request)
        val rows = coroutineScope {
            result
                ?.items
                .orEmpty()
                .map { row ->
                    async { row.copy(list = covers.featured(prepare(row.list), home = true)) }
                }
                .awaitAll()
                .filter { it.list.isNotEmpty() }
        }
        return if (rows.isEmpty()) {
            val recent = if (result == null) cachedRows(cached, HOME_RECOVERY_AGE_NANOS) else null
            newHomePageResponse(recent?.items.orEmpty(), false)
        } else {
            val response = newHomePageResponse(rows, result?.hasNext == true)
            if (page == 1 && key.filtered == ContentPolicy.enabledFor(providerId))
                recentHome[key] = CachedHome(System.nanoTime(), response)
            response
        }
    }

    private val fastDomashka = providerId == "Domashka"
    val fastHome
        get() = fastDomashka || (source as? NoodlePosterSource)?.fastHomeCovers == true

    val catalogueReview = providerId == "Poebon" || providerId == "SexStudentki"
    val fastReview = providerId == "TubeSafari" || providerId == "HurtSex"

    suspend fun standard(page: Int, request: MainPageRequest): HomePageResponse? {
        val lookAhead =
            if (fastReview || fastDomashka || catalogueReview || providerId == "Strip2") 0L
            else HOME_LOOKAHEAD_MS
        val openingSize = if (providerId == "Poebon") POEBON_OPENING_SIZE else null
        return randomHome.page(
            page,
            request,
            providerId == "NoodleMagazine",
            lookAhead,
            openingSize,
        ) { number ->
            if (fastReview || fastDomashka || catalogueReview)
                Network.catalogue { source.getMainPage(number, request) }
            else source.getMainPage(number, request)
        }
    }
}
